package com.html_reader.files

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.LifecycleCoroutineScope
import com.html_reader.R
import com.html_reader.TransferCacheProtection
import core.common.EntryNameValidator
import core.database.entity.NetworkConfigEntity
import core.database.entity.enums.NetworkProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

interface FilesRemoteHost {
    val hostContext: Context
    val hostCacheDir: File
    val hostLifecycleScope: LifecycleCoroutineScope
    fun isAttached(): Boolean
    fun string(resId: Int): String
    fun updateStatus(value: String, isError: Boolean)
    fun updateCurrentDirLabel()
    fun prepareRemoteBrowse(createActionLabelRes: Int)
    fun onRemoteEntriesLoaded(entries: List<BrowserEntry>)
    fun onRemoteEntriesLoadFailed(message: String)
    fun setOperationButtonsEnabled(enabled: Boolean)
    fun showOperationProgress()
    fun hideOperationProgress()
    fun openDownloadedFile(
        file: File,
        displayName: String,
        isBackground: Boolean,
        transferLease: TransferCacheProtection.Lease? = null
    ): Boolean
    fun reloadEntriesAfterRemoteMutation()
    fun persistCurrentDir()
    fun formatNetworkError(error: Throwable, protocol: NetworkProtocol): String
    /** 独占互斥：本地文件操作、远程文件操作与上传下载共用同一把锁，避免并发写进度与列表。 */
    fun tryAcquireOperationLock(): Boolean
    fun releaseOperationLock()
}

/**
 * FTP/SMB 浏览、下载、上传与文件操作的控制器。
 * 从 FilesFragment 拆出，Fragment 只负责本地 UI 状态绑定与事件转发。
 */
class FilesRemoteController(
    private val host: FilesRemoteHost,
    private val supportedExtensions: Set<String>
) {
    var ftpConfig: NetworkConfigEntity? = null
    var smbConfig: NetworkConfigEntity? = null
    var ftpCurrentPath: String = "/"
    var smbCurrentPath: String = "/"
    var ftpResolvedCharset: String? = null
    val ftpDecodeCache: MutableMap<String, String> = ConcurrentHashMap()

    private var loadToken: Long = 0L
    private var remoteLoadJob: Job? = null

    fun cancelRemoteLoad() {
        remoteLoadJob?.cancel()
        loadToken++
    }

    fun syncFromSession(
        ftpConfig: NetworkConfigEntity?,
        ftpResolvedCharset: String?,
        ftpCurrentPath: String,
        smbConfig: NetworkConfigEntity?,
        smbCurrentPath: String
    ) {
        this.ftpConfig = ftpConfig
        this.ftpResolvedCharset = ftpResolvedCharset
        this.ftpCurrentPath = ftpCurrentPath
        this.smbConfig = smbConfig
        this.smbCurrentPath = smbCurrentPath
    }

    fun loadFtpEntries() {
        val config = ftpConfig
        if (config == null) {
            host.updateStatus(host.string(R.string.files_status_invalid_start_path), isError = true)
            return
        }
        host.prepareRemoteBrowse(R.string.action_upload_file)
        if (!isFtpAutoEncoding(config)) {
            ftpResolvedCharset = configuredFtpCharsetName(config)
        }
        ftpDecodeCache.clear()
        val previousCharset = ftpResolvedCharset
        val requestPath = ftpCurrentPath
        loadRemoteEntries(
            config = config,
            protocol = NetworkProtocol.FTP,
            loadingText = host.string(R.string.files_status_ftp_loading),
            fetcher = { fetchFtpEntries(it, requestPath, previousCharset) },
            onCommit = { result ->
                ftpResolvedCharset = result.resolvedCharset
                ftpDecodeCache.clear()
                ftpDecodeCache.putAll(result.decodeCache)
            }
        )
    }

    fun loadSmbEntries() {
        val config = smbConfig
        if (config == null) {
            host.updateStatus(host.string(R.string.files_status_invalid_start_path), isError = true)
            return
        }
        host.prepareRemoteBrowse(R.string.action_new_folder)
        val requestPath = smbCurrentPath
        loadRemoteEntries(
            config = config,
            protocol = NetworkProtocol.SMB,
            loadingText = host.string(R.string.files_status_smb_loading),
            fetcher = { FtpFetchResult(FilesSmbGateway.fetchEntries(it, requestPath, supportedExtensions)) }
        )
    }

    fun openFtpFile(entry: BrowserEntry, isBackground: Boolean = false) {
        openRemoteFile(
            entry = entry,
            isBackground = isBackground,
            protocol = NetworkProtocol.FTP,
            downloadingStatus = host.string(R.string.files_status_ftp_downloading),
            resolveConfig = { ftpConfig },
            resolveRemotePath = { it.ftpPath },
            downloader = { config, remotePath, displayName ->
                FilesTransferGateway.downloadFtpToLocalProtected(
                    cacheDir = host.hostCacheDir,
                    config = config,
                    remotePath = remotePath,
                    displayName = displayName,
                    charset = ftpEffectiveCharset(config)
                )
            }
        )
    }

    fun openSmbFile(entry: BrowserEntry, isBackground: Boolean = false) {
        openRemoteFile(
            entry = entry,
            isBackground = isBackground,
            protocol = NetworkProtocol.SMB,
            downloadingStatus = host.string(R.string.files_status_smb_downloading),
            resolveConfig = { smbConfig },
            resolveRemotePath = { it.smbPath },
            downloader = { config, remotePath, displayName ->
                FilesTransferGateway.downloadSmbToLocalProtected(
                    cacheDir = host.hostCacheDir,
                    config = config,
                    remotePath = remotePath,
                    displayName = displayName
                )
            }
        )
    }

    fun uploadDocumentToFtp(uri: Uri) {
        uploadRemoteDocument(
            protocol = NetworkProtocol.FTP,
            uploadingStatus = host.string(R.string.files_status_ftp_uploading),
            uploadedStatus = host.string(R.string.files_status_ftp_uploaded),
            resolveConfig = { ftpConfig },
            uploader = { config, attempt ->
                FilesTransferGateway.uploadToFtp(
                    contentResolver = host.hostContext.contentResolver,
                    uri = uri,
                    config = config,
                    currentPath = ftpCurrentPath,
                    charset = ftpEffectiveCharset(config),
                    attempt = attempt
                )
            }
        )
    }

    fun uploadDocumentToSmb(uri: Uri) {
        uploadRemoteDocument(
            protocol = NetworkProtocol.SMB,
            uploadingStatus = host.string(R.string.files_status_smb_uploading),
            uploadedStatus = host.string(R.string.files_status_smb_uploaded),
            resolveConfig = { smbConfig },
            uploader = { config, attempt ->
                FilesTransferGateway.uploadToSmb(
                    contentResolver = host.hostContext.contentResolver,
                    uri = uri,
                    config = config,
                    currentPath = smbCurrentPath,
                    attempt = attempt
                )
            }
        )
    }

    fun createSmbFolder(name: String) {
        if (!EntryNameValidator.isValidSmb(name)) {
            host.updateStatus(host.string(R.string.files_error_invalid_name), isError = true)
            return
        }
        val config = smbConfig ?: return
        runNetworkSmbOperation {
            FilesSmbGateway.createFolder(config, smbCurrentPath, name)
        }
    }

    fun renameSmbEntry(entry: BrowserEntry, newName: String) {
        if (!EntryNameValidator.isValidSmb(newName)) {
            host.updateStatus(host.string(R.string.files_error_invalid_name), isError = true)
            return
        }
        val config = smbConfig ?: return
        runNetworkSmbOperation {
            FilesSmbGateway.renameEntry(config, entry, newName)
        }
    }

    fun deleteSmbEntry(entry: BrowserEntry) {
        val config = smbConfig ?: return
        runNetworkSmbOperation {
            FilesSmbGateway.deleteEntry(config, entry)
        }
    }

    fun ftpEffectiveCharset(config: NetworkConfigEntity): String =
        configuredFtpCharsetName(config) ?: ftpResolvedCharset ?: "UTF-8"

    fun isFtpAutoEncoding(config: NetworkConfigEntity?): Boolean {
        val encoding = config?.encoding
        return encoding.isNullOrBlank() || encoding.equals("Auto", ignoreCase = true)
    }

    fun configuredFtpCharsetName(config: NetworkConfigEntity?): String? {
        val encoding = config?.encoding?.trim().orEmpty()
        if (encoding.isBlank() || encoding.equals("Auto", ignoreCase = true)) {
            return null
        }
        return encoding
    }

    private fun loadRemoteEntries(
        config: NetworkConfigEntity,
        protocol: NetworkProtocol,
        loadingText: String,
        fetcher: suspend (NetworkConfigEntity) -> FtpFetchResult,
        onCommit: (FtpFetchResult) -> Unit = {}
    ) {
        cancelRemoteLoad()
        host.updateStatus(loadingText, isError = false)
        host.updateCurrentDirLabel()
        val token = ++loadToken
        remoteLoadJob = host.hostLifecycleScope.launch {
            try {
                val result = fetcher(config)
                if (host.isAttached() && token == loadToken) {
                    onCommit(result)
                    host.onRemoteEntriesLoaded(result.entries)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Throwable) {
                if (host.isAttached() && token == loadToken) {
                    host.onRemoteEntriesLoadFailed(host.formatNetworkError(error, protocol))
                }
            }
        }
    }

    private suspend fun fetchFtpEntries(
        config: NetworkConfigEntity,
        path: String,
        previousResolvedCharset: String?
    ): FtpFetchResult = withContext(Dispatchers.IO) {
        val url = URL(FilesNetworkGateway.buildFtpUrl(config, path, "d", ftpEffectiveCharset(config)))
        val connection = url.openConnection().apply {
            connectTimeout = FilesTransferGateway.FTP_CONNECT_TIMEOUT_MS
            readTimeout = FilesTransferGateway.FTP_READ_TIMEOUT_MS
        }
        val lines = connection.getInputStream().bufferedReader(Charsets.ISO_8859_1).use { it.readLines() }
        val localDecodeCache = mutableMapOf<String, String>()
        val parseResult = FilesFtpCodec.parseEntries(
            lines = lines,
            path = path,
            configuredCharset = configuredFtpCharsetName(config),
            previousResolvedCharset = previousResolvedCharset,
            supportedExtensions = supportedExtensions,
            decodeCache = localDecodeCache
        )
        Log.d(
            "FilesRemoteController",
            "ftp_charset_decision charset=${parseResult.resolvedCharset} source=FTP path=$path sample_count=${lines.size}"
        )
        FtpFetchResult(
            entries = parseResult.entries,
            resolvedCharset = parseResult.resolvedCharset,
            decodeCache = localDecodeCache
        )
    }

    private data class FtpFetchResult(
        val entries: List<BrowserEntry>,
        val resolvedCharset: String? = null,
        val decodeCache: Map<String, String> = emptyMap()
    )

    private fun openRemoteFile(
        entry: BrowserEntry,
        isBackground: Boolean,
        protocol: NetworkProtocol,
        downloadingStatus: String,
        resolveConfig: () -> NetworkConfigEntity?,
        resolveRemotePath: (BrowserEntry) -> String?,
        downloader: suspend (NetworkConfigEntity, String, String) -> ProtectedTransferFile
    ) {
        val config = resolveConfig() ?: return
        val remotePath = resolveRemotePath(entry) ?: return
        if (!host.tryAcquireOperationLock()) {
            host.updateStatus(host.string(R.string.files_status_operation_in_progress), isError = true)
            return
        }
        host.updateStatus(downloadingStatus, isError = false)
        host.hostLifecycleScope.launch {
            var lease: TransferCacheProtection.Lease? = null
            var handedOff = false
            try {
                val downloaded = downloader(config, remotePath, entry.name)
                lease = downloaded.lease
                host.updateStatus(host.string(R.string.files_status_done), isError = false)
                handedOff = host.openDownloadedFile(downloaded.file, entry.name, isBackground, lease)
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Throwable) {
                host.updateStatus(host.formatNetworkError(error, protocol), isError = true)
            } finally {
                if (!handedOff) {
                    lease?.release()
                }
                host.releaseOperationLock()
            }
        }
    }

    private fun uploadRemoteDocument(
        protocol: NetworkProtocol,
        uploadingStatus: String,
        uploadedStatus: String,
        resolveConfig: () -> NetworkConfigEntity?,
        uploader: suspend (NetworkConfigEntity, FilesUploadAttempt) -> Unit
    ) {
        val config = resolveConfig() ?: return
        val attempt = FilesPendingUploadStore(host.hostContext).newAttempt()
        if (!host.tryAcquireOperationLock()) {
            host.updateStatus(host.string(R.string.files_status_operation_in_progress), isError = true)
            return
        }
        host.updateStatus(uploadingStatus, isError = false)
        host.hostLifecycleScope.launch {
            try {
                uploader(config, attempt)
                host.updateStatus(uploadedStatus, isError = false)
                host.reloadEntriesAfterRemoteMutation()
            } catch (ce: CancellationException) {
                if (attempt.remoteWriteMayHaveStarted && host.isAttached()) {
                    host.updateStatus(host.string(R.string.files_status_upload_may_be_partial), isError = true)
                }
                throw ce
            } catch (error: Throwable) {
                host.updateStatus(host.formatNetworkError(error, protocol), isError = true)
            } finally {
                host.releaseOperationLock()
            }
        }
    }

    private fun runNetworkSmbOperation(block: suspend () -> Unit) {
        if (!host.tryAcquireOperationLock()) {
            host.updateStatus(host.string(R.string.files_status_operation_in_progress), isError = true)
            return
        }
        host.setOperationButtonsEnabled(false)
        host.showOperationProgress()
        host.hostLifecycleScope.launch {
            var succeeded = false
            try {
                block()
                succeeded = true
                host.updateStatus(host.string(R.string.files_status_done), isError = false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Throwable) {
                host.updateStatus(host.formatNetworkError(error, NetworkProtocol.SMB), isError = true)
            } finally {
                host.releaseOperationLock()
                host.setOperationButtonsEnabled(true)
                host.hideOperationProgress()
                if (succeeded) {
                    host.reloadEntriesAfterRemoteMutation()
                }
                host.persistCurrentDir()
            }
        }
    }
}
