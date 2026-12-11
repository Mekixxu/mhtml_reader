package core.reader.tab

import core.cache.CacheLease
import core.cache.CacheOpenManager
import core.cache.TabCacheRegistry
import core.cache.model.ContentType
import core.common.AppError
import core.common.DispatcherProvider
import core.data.repo.HistoryRepository
import core.database.entity.enums.FileType
import core.reader.model.OpenRequest
import core.reader.model.OpenState
import core.reader.model.ReaderTab
import core.reader.model.ReadingPosition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Tab 管理：
 * - openNewTab：统一走 CacheOpenManager.openToCache（复制到缓存后才可读）
 * - 保护交接：拷贝/缓存命中即持有租约，在状态同步区内先 `transferToTab` 再发布可观察状态，
 *   杜绝「Flow 结束 → 尚未 bind」的保护空窗（Q2）。
 * - closeTab：先撤销可观察状态与引用，最后一个引用消失后才允许清理缓存文件
 * - 进度恢复：从 history 精确读取对应 path 的记录（禁止 getRecent(1) 这种错误逻辑）
 */
class DefaultReaderTabManager(
    private val cacheOpenManager: CacheOpenManager,
    private val tabCacheRegistry: TabCacheRegistry,
    private val historyRepo: HistoryRepository,
    private val dispatcherProvider: DispatcherProvider
) : ReaderTabManager {

    private val _tabs = kotlinx.coroutines.flow.MutableStateFlow<List<ReaderTab>>(emptyList())
    override fun observeTabs(): kotlinx.coroutines.flow.StateFlow<List<ReaderTab>> = _tabs

    private val _currentTabId = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    override fun observeCurrentTabId(): kotlinx.coroutines.flow.StateFlow<String?> = _currentTabId

    private val tabStates = LinkedHashMap<String, ReaderTab>()

    override fun openNewTab(request: OpenRequest): Flow<OpenState> = flow {
        // 0) 检查是否已存在同一路径且同版本的 tab，若有则直接复用
        val existingTab = synchronized(tabStates) {
            tabStates.values.firstOrNull {
                it.sourcePathRaw == request.source.raw && it.versionStamp == request.versionStamp
            }?.also { existing ->
                if (!request.background) {
                    _currentTabId.value = existing.tabId // Auto-switch to existing
                }
            }
        }
        if (existingTab != null) {
            emit(OpenState.Ready(existingTab))
            return@flow
        }

        emit(OpenState.Loading)

        val tabId = UUID.randomUUID().toString()
        val historyKey = request.source.raw

        val (contentType, extName) = inferContentTypeAndExt(request.fileType, request.fileName)

        // 长度：本地已存在文件取真实字节数（0 为已知空文件）；SAF/网络等无法预知长度时为 null
        val knownTotalBytes: Long? = when (request.source) {
            is core.vfs.model.VfsPath.LocalFile -> File(request.source.filePath).takeIf { it.exists() }?.length()
            else -> null
        }
        var copyFailure: Throwable? = null
        var lease: CacheLease? = null

        try {
            // 1) 拷贝到缓存（并把拷贝进度转发出去）
            try {
                cacheOpenManager.openToCache(
                    src = request.source,
                    totalBytes = knownTotalBytes,
                    contentType = contentType,
                    versionStamp = request.versionStamp,
                    extName = extName
                ).collect { result ->
                    result.fold(
                        onSuccess = { progress ->
                            // 成功帧携带保护租约；此处接管，直到移交给标签或放弃时释放
                            progress.lease?.let { lease = it }
                            emit(OpenState.Copying(progress.copiedBytes, progress.totalBytes))
                        },
                        onFailure = { t ->
                            copyFailure = t
                        }
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                copyFailure = t
            }
            copyFailure?.let { t ->
                // 保留 CacheOpenManager 的类型化 AppError，UI 才能命中具体文案；普通异常才包装 IoError。
                val error = t as? AppError ?: AppError.IoError(t.message ?: "copy to cache failed", t)
                emit(OpenState.Error(error))
                return@flow
            }

            val cacheKey = cacheOpenManager.generateCacheKey(
                src = request.source,
                contentType = contentType,
                size = knownTotalBytes,
                versionStamp = request.versionStamp
            )
            val cacheFile = cacheOpenManager.resolveCacheFile(
                contentType = contentType,
                cacheKey = cacheKey,
                extName = extName ?: contentType.defaultExt()
            )
            val cacheFilePath = cacheFile.path
            // 只对明确完整的结果建 Ready：成品必须存在，且已知长度时必须与源长度一致
            val committedLength = cacheFile.takeIf { it.exists() }?.length()
            if (committedLength == null || (knownTotalBytes != null && committedLength != knownTotalBytes)) {
                emit(OpenState.Error(AppError.IoError("cache file not committed or incomplete", null)))
                return@flow
            }

            // 2) 恢复进度（精确按 path 查询）
            val position = withContext(dispatcherProvider.io) {
                val hist = historyRepo.getByPath(historyKey)
                ReadingPosition(
                    progress = hist?.progress ?: 0f,
                    pageIndex = hist?.pageIndex ?: -1
                )
            }

            // 3) 建 tab + 在同步区内交接保护后再发布
            val tab = ReaderTab(
                tabId = tabId,
                sourcePathRaw = historyKey,
                versionStamp = request.versionStamp,
                fileType = request.fileType,
                cacheKey = cacheKey,
                cacheFilePath = cacheFilePath,
                title = request.fileName,
                lastKnownProgress = position.progress.coerceIn(0f, 1f),
                lastKnownPageIndex = position.pageIndex
            )

            val duplicatedTab = synchronized(tabStates) {
                val duplicate = tabStates.values.firstOrNull {
                    it.sourcePathRaw == historyKey && it.versionStamp == request.versionStamp
                }
                if (duplicate == null) {
                    // 先移交保护所有权，再发布可观察状态：不得先发出 tabs 再补绑定
                    lease?.transferToTab(tabId)
                    tabStates[tabId] = tab
                    _tabs.value = tabStates.values.toList()
                    if (!request.background) {
                        _currentTabId.value = tabId
                    }
                } else if (!request.background) {
                    _currentTabId.value = duplicate.tabId
                }
                duplicate
            }

            if (duplicatedTab != null) {
                emit(OpenState.Ready(duplicatedTab))
                return@flow
            }

            emit(OpenState.Ready(tab))

            // 4) history：recordOpen 不应强行覆盖旧进度；建议仅 upsert title/fileType/lastAccess
            historyRepo.recordOpen(historyKey, request.fileType, request.fileName)
        } finally {
            // 去重/失败/取消等放弃路径释放未移交的保护；已移交时为空操作
            withContext(NonCancellable) {
                lease?.release()
            }
        }
    }.flowOn(dispatcherProvider.io)

    override suspend fun closeTab(tabId: String) {
        // 1) 先撤销可观察状态与所属引用
        synchronized(tabStates) {
            tabStates.remove(tabId)
            val snapshot = tabStates.values.toList()
            _tabs.value = snapshot
            if (_currentTabId.value == tabId) {
                _currentTabId.value = snapshot.lastOrNull()?.tabId
            }
        }

        // 2) 最后一个引用消失后才允许清理缓存文件（计数归零由 registry 判定）
        withContext(NonCancellable + dispatcherProvider.io) {
            tabCacheRegistry.onTabClosed(tabId)
        }
    }

    override suspend fun closeAll() {
        val ids = synchronized(tabStates) { tabStates.keys.toList() }
        ids.forEach { closeTab(it) }
        synchronized(tabStates) {
            if (tabStates.isEmpty()) {
                _currentTabId.value = null
            }
        }
    }

    override suspend fun switchTo(tabId: String) {
        synchronized(tabStates) {
            if (tabStates.containsKey(tabId)) {
                _currentTabId.value = tabId
            }
        }
    }

    private fun inferContentTypeAndExt(fileType: FileType, fileName: String): Pair<ContentType, String?> {
        val rawExt = fileName.substringAfterLast('.', missingDelimiterValue = "").lowercase()
        val ext = rawExt.takeIf { SAFE_EXT_PATTERN.matches(it) }
        val ct = when (fileType) {
            FileType.PDF -> ContentType.PDF
            FileType.MHTML -> ContentType.MHTML
            FileType.HTML -> ContentType.HTML
            else -> ContentType.WEB
        }
        return ct to ext
    }

    private fun ContentType.defaultExt(): String = when (this) {
        ContentType.PDF -> "pdf"
        ContentType.MHTML -> "mhtml"
        ContentType.HTML -> "html"
        ContentType.WEB -> "web"
        ContentType.UNKNOWN -> "tmp"
    }

    private companion object {
        val SAFE_EXT_PATTERN = Regex("^[a-z0-9]{1,10}$")
    }
}
