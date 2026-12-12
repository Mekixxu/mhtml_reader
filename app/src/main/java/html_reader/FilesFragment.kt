package com.html_reader

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.app.AlertDialog
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.lifecycle.lifecycleScope
import com.html_reader.files.BrowseSource
import com.html_reader.files.BrowserEntry
import com.html_reader.files.FilesBrowseRequestGuard
import com.html_reader.files.FilesEntryMetaBuilder
import com.html_reader.files.FilesErrorFormatter
import com.html_reader.files.FilesRemoteController
import com.html_reader.files.FilesRemoteHost
import com.html_reader.files.FilesNavigateUpHelper
import com.html_reader.files.FilesOperationRunner
import com.html_reader.files.FilesOperationUiBinder
import com.html_reader.files.FilesPathHelper
import com.html_reader.files.FilesListItemResolver
import com.html_reader.files.FilesNetworkGateway
import com.html_reader.files.FilesPendingUploadStore
import com.html_reader.files.FilesScrollStateStore
import com.html_reader.files.FilesStatusUiHelper
import com.html_reader.files.NetworkErrorTexts
import com.html_reader.files.FilesUiBinder
import com.html_reader.files.isSamePathAs
import core.common.AppError
import core.common.DefaultDispatcherProvider
import core.common.UrlCredentialSanitizer
import core.data.repo.FavoritesRepository
import core.data.repo.NetworkConfigRepository
import core.database.entity.enums.FileType
import core.database.entity.enums.NetworkProtocol
import core.fileops.model.FileOpRequest
import core.fileops.usecase.ExecuteFileOpUseCase
import core.fileops.util.NameConflictResolver
import core.reader.model.OpenRequest
import core.reader.model.OpenState
import core.reader.usecase.InferFileTypeUseCase
import core.reader.vm.ReaderViewModel
import core.session.repo.FolderSessionRepository
import core.vfs.local.LocalFileSystem
import core.vfs.model.VfsPath
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

class FilesFragment : Fragment(), FilesRemoteHost {
    internal lateinit var queryInput: EditText
    internal lateinit var sortSpinner: Spinner
    private lateinit var fontSizeSpinner: Spinner
    internal lateinit var currentDirLabel: TextView
    internal lateinit var operationStatusLabel: TextView
    internal lateinit var displayOptionsButton: Button
    internal lateinit var displayOptionsPanel: LinearLayout
    internal lateinit var operationProgress: ProgressBar
    internal lateinit var actionUpButton: Button
    internal lateinit var actionCreateButton: Button
    internal lateinit var emptyLabel: TextView
    internal lateinit var listView: android.widget.ListView
    internal lateinit var adapter: ArrayAdapter<BrowserEntry>
    internal lateinit var executeFileOpUseCase: ExecuteFileOpUseCase
    internal lateinit var folderSessionRepository: FolderSessionRepository
    internal lateinit var favoritesRepository: FavoritesRepository
    internal lateinit var networkConfigRepository: NetworkConfigRepository
    internal lateinit var currentSessionStore: AppCurrentSessionStore
    internal lateinit var sessionSourceStore: AppSessionSourceStore
    internal lateinit var readerViewModel: ReaderViewModel

    internal val allEntries = mutableListOf<BrowserEntry>()
    internal val displayedEntries = mutableListOf<BrowserEntry>()
    internal var currentDir: File? = null
    internal var selectedEntry: BrowserEntry? = null
    internal var operationRunning = false
    private var operationButtonsEnabled = true
    private var pendingUploadStore: FilesPendingUploadStore? = null
    internal var currentSessionId: Long? = null
    internal var initialNetworkConfigId: Long? = null
    internal var requestedNetworkEntry: Boolean = false
    internal var initialStartPath: String? = null
    internal var initialSafTreeUri: String? = null
    internal var currentNetworkLabel: String? = null
    internal var browseSource: BrowseSource = BrowseSource.LOCAL
    internal var localLoadJob: Job? = null
    internal var scrollRestoreGeneration: Long = 0L
    internal val filesBrowseRequestGuard = FilesBrowseRequestGuard()
    internal lateinit var remoteController: FilesRemoteController
    internal var currentNameTextSizeSp: Float = 16f
    internal val supportedExtensions = setOf("mht", "mhtml", "pdf")
    internal val ftpUploadLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            remoteController.uploadDocumentToFtp(uri)
        }
    }
    internal val smbUploadLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            remoteController.uploadDocumentToSmb(uri)
        }
    }

    companion object {
        private const val ARG_NETWORK_CONFIG_ID = "arg_network_config_id"
        private const val ARG_START_PATH = "arg_start_path"
        private const val ARG_SAF_TREE_URI = "arg_saf_tree_uri"
        private const val KEY_NAME_FONT_SIZE_INDEX = "name_font_size_index"
        private const val KEY_QUERY_TEXT = "query_text"
        private const val FONT_INDEX_SMALL = 0
        private const val FONT_INDEX_MEDIUM = 1
        private const val FONT_INDEX_LARGE = 2
        private const val SORT_INDEX_NAME_ASC = 0
        private const val SORT_INDEX_NAME_DESC = 1
        private const val SORT_INDEX_MODIFIED_DESC = 2
        private const val SORT_INDEX_SIZE_DESC = 3
        private const val SORT_INDEX_SIZE_ASC = 4
        private const val MAX_PENDING_UPLOADS_IN_STATUS = 3
        private const val FILES_PARENT_HEADER_COUNT = 1
        private const val LARGE_FONT_WRAP_SCALE = 1.5f

        fun newInstance(networkConfigId: Long): FilesFragment {
            return FilesFragment().apply {
                arguments = Bundle().apply {
                    putLong(ARG_NETWORK_CONFIG_ID, networkConfigId)
                }
            }
        }

        fun newInstanceForNetworkPath(networkConfigId: Long, path: String): FilesFragment {
            return FilesFragment().apply {
                arguments = Bundle().apply {
                    putLong(ARG_NETWORK_CONFIG_ID, networkConfigId)
                    putString(ARG_START_PATH, path)
                }
            }
        }

        fun newInstanceForPath(path: String): FilesFragment {
            return FilesFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_START_PATH, path)
                }
            }
        }

        fun newInstanceForSafTree(treeUri: String): FilesFragment {
            return FilesFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_SAF_TREE_URI, treeUri)
                }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_files, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        pendingUploadStore = FilesPendingUploadStore(requireContext().applicationContext)
        val filesList = view.findViewById<android.widget.ListView>(R.id.files_list)
        val parentHeader = LayoutInflater.from(requireContext())
            .inflate(R.layout.item_files_parent, filesList, false)
        filesList.addHeaderView(parentHeader, null, false)
        val ui = FilesUiBinder.bind(view, parentHeader)
        queryInput = ui.queryInput
        sortSpinner = ui.sortSpinner
        fontSizeSpinner = ui.fontSizeSpinner
        currentDirLabel = ui.currentDirLabel
        displayOptionsButton = ui.displayOptionsButton
        displayOptionsPanel = ui.displayOptionsPanel
        operationStatusLabel = ui.operationStatusLabel
        operationProgress = ui.operationProgress
        actionUpButton = ui.actionUpButton
        actionCreateButton = ui.actionCreateButton
        emptyLabel = ui.emptyLabel
        listView = ui.listView
        actionUpButton.setOnClickListener { navigateUp() }

        adapter = object : ArrayAdapter<BrowserEntry>(requireContext(), R.layout.item_files_entry, displayedEntries) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val itemView = convertView ?: LayoutInflater.from(context).inflate(R.layout.item_files_entry, parent, false)
                val item = getItem(position) ?: return itemView
                val text1 = itemView.findViewById<TextView>(R.id.files_item_name)
                val text2 = itemView.findViewById<TextView>(R.id.files_item_meta)

                val namePart = item.name

                val typeLabel = if (item.isDirectory) getString(R.string.icon_dir) else getString(R.string.icon_file)
                val sizeLabel = if (item.isDirectory) "" else formatSize(item.sizeBytes)
                val timeLabel = item.modifiedText ?: item.modifiedEpochMs?.let { DateFormat.getDateTimeInstance().format(Date(it)) }.orEmpty()
                val metaPart = FilesEntryMetaBuilder.build(sizeLabel = sizeLabel, timeLabel = timeLabel)

                val selectedPrefix = if (item.isSamePathAs(selectedEntry)) "▶ " else ""
                
                text1.text = "$selectedPrefix$typeLabel $namePart"
                text1.setTextSize(currentNameTextSizeSp)
                text2.text = metaPart
                return itemView
            }
        }
        listView.adapter = adapter
        listView.isFastScrollEnabled = true

        initDependencies()
        initOpenArguments()
        updateUpNavigationEnabled()

        sortSpinner.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            listOf(
                getString(R.string.sort_name_asc),
                getString(R.string.sort_name_desc),
                getString(R.string.sort_modified_desc),
                getString(R.string.sort_size_desc),
                getString(R.string.sort_size_asc)
            )
        )

        sortSpinner.setSelection(2, false)
        sortSpinner.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                scrollRestoreGeneration++
                renderEntries()
                val sessionId = currentSessionId
                if (sessionId != null) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        folderSessionRepository.updateSortOption(sessionId, position)
                    }
                }
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        })

        fontSizeSpinner.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            listOf(
                getString(R.string.files_font_small),
                getString(R.string.files_font_medium),
                getString(R.string.files_font_large)
            )
        )
        val initialFontSizeIndex = readFontSizeIndex()
        applyNameTextSize(initialFontSizeIndex)
        fontSizeSpinner.setSelection(initialFontSizeIndex, false)
        fontSizeSpinner.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                applyNameTextSize(position)
                writeFontSizeIndex(position)
                scrollRestoreGeneration++
                adapter.notifyDataSetChanged()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        })

        queryInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                saveQueryText(s?.toString().orEmpty())
                scrollRestoreGeneration++
                renderEntries()
            }
        })

        displayOptionsButton.setOnClickListener {
            val expanded = displayOptionsPanel.visibility != View.VISIBLE
            displayOptionsPanel.visibility = if (expanded) View.VISIBLE else View.GONE
            val label = getString(
                if (expanded) R.string.files_hide_display_options else R.string.files_display_options
            )
            displayOptionsButton.text = label
            displayOptionsButton.contentDescription = label
        }

        currentDirLabel.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.files_current_location_title)
                .setMessage(UrlCredentialSanitizer.sanitizeText(currentDirLabel.text.toString()))
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
        currentDirLabel.contentDescription = getString(R.string.files_current_location_title)

        listView.onItemClickListener = AdapterView.OnItemClickListener { parent, _, position, _ ->
            val item = parent?.let { FilesListItemResolver.entryAt(it, position) }
                ?: return@OnItemClickListener
            if (item.isDirectory) {
                if (isNavigationBlocked()) return@OnItemClickListener
                if (browseSource == BrowseSource.FTP) {
                    remoteController.ftpCurrentPath = item.ftpPath ?: remoteController.ftpCurrentPath
                    selectedEntry = null
                    loadEntries()
                    persistCurrentDir()
                    return@OnItemClickListener
                }
                if (browseSource == BrowseSource.SMB) {
                    remoteController.smbCurrentPath = item.smbPath ?: remoteController.smbCurrentPath
                    selectedEntry = null
                    loadEntries()
                    persistCurrentDir()
                    return@OnItemClickListener
                }
                currentDir = item.localFile
                selectedEntry = null
                loadEntries()
                persistCurrentDir()
            } else {
                // Direct open logic：打开前先记录当前目录，避免返回时位置丢失
                selectedEntry = null
                persistCurrentDir()
                if (browseSource == BrowseSource.FTP) {
                    remoteController.openFtpFile(item)
                } else if (browseSource == BrowseSource.SMB) {
                    remoteController.openSmbFile(item)
                } else {
                    val path = item.localFile?.absolutePath ?: return@OnItemClickListener
                    (activity as? MainActivity)?.showReaderModeWithPath(path)
                }
            }
        }

        listView.onItemLongClickListener = AdapterView.OnItemLongClickListener { parent, _, position, _ ->
            val item = parent?.let { FilesListItemResolver.entryAt(it, position) }
                ?: return@OnItemLongClickListener true
            showEntryActions(item)
            true
        }

        actionCreateButton.setOnClickListener {
            if (browseSource == BrowseSource.FTP) {
                ftpUploadLauncher.launch(arrayOf("*/*"))
                return@setOnClickListener
            }
            if (browseSource == BrowseSource.SMB) {
                promptSmbCreateAction()
                return@setOnClickListener
            }
            promptText(
                title = getString(R.string.files_create_folder_title),
                hint = getString(R.string.files_input_hint_folder_name),
                initialValue = ""
            ) { folderName ->
                runOperation(
                    FileOpRequest.CreateFolder(
                        parentDir = currentDirFile().toVfsPath(),
                        name = folderName
                    )
                )
            }
        }

        updateStatus(getString(R.string.files_status_idle), isError = false)
        restoreQueryText()
        restoreSessionAndLoad()
        ensureStoragePermissionIfNeeded()
    }

    private fun browserPrefs() =
        requireContext().getSharedPreferences(FilesScrollStateStore.PREFS_NAME, Context.MODE_PRIVATE)

    internal fun saveQueryText(value: String) {
        browserPrefs().edit().putString(KEY_QUERY_TEXT, value).apply()
    }

    internal fun restoreQueryText() {
        queryInput.setText(browserPrefs().getString(KEY_QUERY_TEXT, "").orEmpty())
        queryInput.setSelection(queryInput.text?.length ?: 0)
    }

    /**
     * 保存当前会话当前路径的列表滚动位置（本地/FTP/SMB 通用，按会话维度持久化）。
     */
    internal fun saveScrollState() {
        val sessionId = currentSessionId ?: return
        val path = currentBrowsePathForScroll() ?: return
        val child = listView.getChildAt(0) ?: return
        FilesScrollStateStore.save(
            context = requireContext(),
            sessionId = sessionId,
            path = path,
            position = listView.firstVisiblePosition,
            top = child.top
        )
    }

    internal fun restoreScrollState() {
        val generation = ++scrollRestoreGeneration
        val sessionId = currentSessionId ?: return
        val path = currentBrowsePathForScroll() ?: return
        val state = FilesScrollStateStore.restore(
            context = requireContext(),
            sessionId = sessionId,
            path = path,
            headerCount = FILES_PARENT_HEADER_COUNT
        ) ?: return
        val targetList = listView
        val lastPosition = (targetList.count - 1).coerceAtLeast(0)
        val position = state.position.coerceIn(0, lastPosition)
        targetList.post {
            if (view == null ||
                listView !== targetList ||
                currentSessionId != sessionId ||
                currentBrowsePathForScroll() != path ||
                scrollRestoreGeneration != generation
            ) return@post
            targetList.setSelectionFromTop(position, state.top)
        }
    }

    private fun currentBrowsePathForScroll(): String? = FilesPathHelper.pathForPersist(
        browseSource,
        currentDir,
        remoteController.ftpCurrentPath,
        remoteController.smbCurrentPath
    )

    private fun initDependencies() {
        val dispatcherProvider = DefaultDispatcherProvider()
        val fileSystem = LocalFileSystem(requireContext().applicationContext, dispatcherProvider)
        val nameConflictResolver = NameConflictResolver(fileSystem, dispatcherProvider)
        executeFileOpUseCase = ExecuteFileOpUseCase(fileSystem, nameConflictResolver, dispatcherProvider)
        folderSessionRepository = FilesRuntime.folderSessionRepository(requireContext())
        favoritesRepository = FilesRuntime.favoritesRepository(requireContext())
        networkConfigRepository = FilesRuntime.networkConfigRepository(requireContext())
        currentSessionStore = FilesRuntime.currentSessionStore(requireContext())
        sessionSourceStore = FilesRuntime.sessionSourceStore(requireContext())
        readerViewModel = ReaderRuntime.viewModel(requireContext())
        remoteController = FilesRemoteController(this, supportedExtensions)
    }

    private fun initOpenArguments() {
        initialNetworkConfigId = arguments?.getLong(ARG_NETWORK_CONFIG_ID)?.takeIf { it > 0L }
        requestedNetworkEntry = initialNetworkConfigId != null
        initialStartPath = arguments?.getString(ARG_START_PATH)?.trim()?.takeIf { it.isNotBlank() }
        initialSafTreeUri = arguments?.getString(ARG_SAF_TREE_URI)?.trim()?.takeIf { it.isNotBlank() }
    }

    internal fun checkStoragePermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager()
        }
        return true
    }

    override fun onResume() {
        super.onResume()
        if (browseSource == BrowseSource.LOCAL && !checkStoragePermission()) {
            // Optional: check again if needed
        }
    }

    override fun onPause() {
        super.onPause()
        // 离开页面（进入阅读器/切到其他页）时持久化目录与列表滚动位置
        saveScrollState()
        persistCurrentDir()
    }

    override fun onDestroyView() {
        // 取消未完成的本地目录加载，避免视图销毁后旧请求回写 UI
        localLoadJob?.cancel()
        localLoadJob = null
        scrollRestoreGeneration++
        pendingUploadStore = null
        super.onDestroyView()
    }

    fun navigateUp(): Boolean {
        if (isNavigationBlocked()) return true
        val plan = FilesNavigateUpHelper.plan(
            browseSource,
            currentDirFile(),
            remoteController.ftpCurrentPath,
            remoteController.smbCurrentPath
        )
        if (plan.localAccessDenied) {
            if (!checkStoragePermission()) requestStoragePermission()
            else Toast.makeText(requireContext(), getString(R.string.files_msg_cannot_access_parent), Toast.LENGTH_SHORT).show()
            return true
        }
        if (!plan.handled) return false
        if (plan.nextFtpPath != null) remoteController.ftpCurrentPath = plan.nextFtpPath
        if (plan.nextSmbPath != null) remoteController.smbCurrentPath = plan.nextSmbPath
        if (plan.nextLocalDir != null) currentDir = plan.nextLocalDir
        selectedEntry = null
        loadEntries()
        persistCurrentDir()
        return true
    }

    private fun applyNameTextSize(index: Int) {
        currentNameTextSizeSp = when (index) {
            FONT_INDEX_SMALL -> 14f
            FONT_INDEX_LARGE -> 18f
            else -> 16f
        }
    }

    private fun readFontSizeIndex(): Int {
        val prefs = requireContext()
            .getSharedPreferences(FilesScrollStateStore.PREFS_NAME, Context.MODE_PRIVATE)
        val value = prefs.getInt(KEY_NAME_FONT_SIZE_INDEX, FONT_INDEX_MEDIUM)
        return when (value) {
            FONT_INDEX_SMALL, FONT_INDEX_MEDIUM, FONT_INDEX_LARGE -> value
            else -> FONT_INDEX_MEDIUM
        }
    }

    private fun writeFontSizeIndex(index: Int) {
        val normalized = when (index) {
            FONT_INDEX_SMALL, FONT_INDEX_MEDIUM, FONT_INDEX_LARGE -> index
            else -> FONT_INDEX_MEDIUM
        }
        requireContext()
            .getSharedPreferences(FilesScrollStateStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_NAME_FONT_SIZE_INDEX, normalized)
            .apply()
    }

    internal fun currentDirFile(): File = currentDir ?: requireContext().filesDir

    private fun updateUpNavigationEnabled() {
        if (view == null || !::actionUpButton.isInitialized) return
        val canNavigateUp = when (browseSource) {
            BrowseSource.FTP -> {
                val path = remoteController.ftpCurrentPath
                FilesNetworkGateway.ftpParentPath(path) != path
            }
            BrowseSource.SMB -> {
                val path = remoteController.smbCurrentPath
                FilesNetworkGateway.smbParentPath(path) != path
            }
            BrowseSource.LOCAL -> currentDirFile().parentFile?.let { parent ->
                parent.exists() && parent.isDirectory
            } == true
        }
        actionUpButton.isEnabled = operationButtonsEnabled && !operationRunning && canNavigateUp
        val label = getString(
            if (canNavigateUp) R.string.action_up else R.string.files_action_up_root
        )
        actionUpButton.text = label
        actionUpButton.contentDescription = label
    }

    private fun isNavigationBlocked(): Boolean =
        operationRunning || !operationButtonsEnabled

    private fun requireLocalSelection(): BrowserEntry? {
        if (browseSource != BrowseSource.LOCAL) {
            Toast.makeText(requireContext(), getString(R.string.files_status_ftp_read_only), Toast.LENGTH_SHORT).show()
            return null
        }
        val selected = selectedEntry
        val local = selected?.localFile
        if (selected == null || local == null || !local.exists()) {
            Toast.makeText(requireContext(), getString(R.string.files_select_item_first), Toast.LENGTH_SHORT).show()
            return null
        }
        return selected
    }

    private fun resolveFileOpErrorMessage(error: AppError): String = when (error) {
        AppError.InvalidName -> getString(R.string.files_error_invalid_name)
        AppError.Conflict -> getString(R.string.files_error_name_conflict)
        AppError.UnsupportedOperation -> getString(R.string.files_status_action_not_supported)
        AppError.PermissionDenied -> getString(R.string.files_error_permission_denied)
        else -> error.message ?: error.javaClass.simpleName
    }

    internal fun runOperation(request: FileOpRequest) {
        if (!tryAcquireOperationLock()) {
            updateStatus(getString(R.string.files_status_operation_in_progress), isError = true)
            return
        }
        FilesOperationUiBinder.onBeforeRun(operationProgress, ::setOperationButtonsEnabled)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                FilesOperationRunner.run(
                    useCase = executeFileOpUseCase,
                    request = request,
                    onStarted = {
                        updateStatus(getString(R.string.files_status_working), isError = false)
                        operationProgress.isIndeterminate = true
                    },
                    onProgress = { progress ->
                        FilesOperationUiBinder.onProgress(operationProgress, progress)
                    },
                    onSuccessPath = { resultPath ->
                        updateStatus(getString(R.string.files_status_done), isError = false)
                        selectResultPath(resultPath)
                    },
                    onError = { error ->
                        updateStatus(resolveFileOpErrorMessage(error), isError = true)
                    }
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                updateStatus(t.message ?: t.javaClass.simpleName, isError = true)
            } finally {
                releaseOperationLock()
                // 视图已销毁时不再触碰 UI/触发新任务
                if (view != null) {
                    FilesOperationUiBinder.onAfterRun(operationProgress, ::setOperationButtonsEnabled)
                    loadEntries()
                    persistCurrentDir()
                }
            }
        }
    }

    override fun tryAcquireOperationLock(): Boolean {
        if (operationRunning) {
            return false
        }
        operationRunning = true
        updateUpNavigationEnabled()
        return true
    }

    override fun releaseOperationLock() {
        operationRunning = false
        updateUpNavigationEnabled()
    }

    internal fun selectResultPath(resultPath: VfsPath?) {
        if (resultPath !is VfsPath.LocalFile) {
            return
        }
        val file = File(resultPath.filePath)
        selectedEntry = BrowserEntry(
            localFile = file,
            name = file.name,
            isDirectory = file.isDirectory,
            sizeBytes = if (file.isDirectory) 0L else file.length(),
            modifiedEpochMs = file.lastModified(),
            modifiedText = null
        )
    }

    internal fun buildCurrentDirText(dir: File): String {
        return FilesPathHelper.buildCurrentDirText(
            browseSource,
            currentNetworkLabel,
            dir,
            remoteController.ftpCurrentPath,
            remoteController.smbCurrentPath
        ) { label, path ->
            getString(R.string.files_current_dir_network_template, label, path)
        }
    }

    override fun persistCurrentDir() {
        val sessionId = currentSessionId ?: return
        val dir = FilesPathHelper.pathForPersist(
            browseSource,
            currentDir,
            remoteController.ftpCurrentPath,
            remoteController.smbCurrentPath
        ) ?: return
        // 使用 Activity 作用域，避免导航到阅读器时 viewLifecycle 销毁取消尚未完成的写入
        val scope = activity?.lifecycleScope ?: viewLifecycleOwner.lifecycleScope
        scope.launch {
            folderSessionRepository.updateCurrentDir(sessionId, dir)
        }
    }

    internal fun defaultRootDir(): File = requireContext().filesDir.parentFile ?: requireContext().filesDir

    override fun setOperationButtonsEnabled(enabled: Boolean) {
        operationButtonsEnabled = enabled
        if (view == null) return
        updateUpNavigationEnabled()
        actionCreateButton.isEnabled = enabled
    }

    internal fun setLocalActionButtonsEnabled(enabled: Boolean) {
        if (view == null) return
        actionCreateButton.isEnabled = enabled
    }

    override fun updateStatus(value: String, isError: Boolean) {
        if (view == null) return
        val store = pendingUploadStore
        val hasPendingUpload = store?.hasPendingUploads() == true
        val baseWarning = getString(R.string.files_status_upload_may_be_partial)
        val warning = if (hasPendingUpload && store != null) {
            buildPendingUploadWarning(store, baseWarning)
        } else {
            null
        }
        val displayValue = when {
            warning == null -> value
            value == baseWarning -> warning
            else -> "$value\n$warning"
        }
        val isIdleWithoutWarning = value == getString(R.string.files_status_idle) && !hasPendingUpload
        operationStatusLabel.visibility = if (isIdleWithoutWarning) View.GONE else View.VISIBLE
        if (isIdleWithoutWarning) {
            FilesStatusUiHelper.clearErrorClick(operationStatusLabel)
            return
        }
        operationStatusLabel.text = displayValue
        // 语义状态色（含暗色主题变体），避免暗色主题下黑色/ho­lo 色不可见
        val colorRes = if (isError || hasPendingUpload) R.color.colorError else R.color.textPrimary
        operationStatusLabel.setTextColor(ContextCompat.getColor(requireContext(), colorRes))

        if (hasPendingUpload && store != null) {
            FilesStatusUiHelper.bindErrorClick(
                context = requireContext(),
                statusView = operationStatusLabel,
                value = displayValue,
                acknowledgeLabel = getString(R.string.files_status_upload_acknowledge),
                onAcknowledge = {
                    store.acknowledgePendingUploads()
                    updateStatus(getString(R.string.files_status_idle), isError = false)
                }
            )
        } else if (isError) {
            FilesStatusUiHelper.bindErrorClick(requireContext(), operationStatusLabel, displayValue)
        } else {
            FilesStatusUiHelper.clearErrorClick(operationStatusLabel)
        }
    }

    private fun buildPendingUploadWarning(store: FilesPendingUploadStore, baseWarning: String): String {
        val descriptions = store.pendingDescriptions()
        val details = descriptions.take(MAX_PENDING_UPLOADS_IN_STATUS)
            .map { getString(R.string.files_status_upload_pending_target, it) }
        val remaining = descriptions.size - details.size
        return buildString {
            append(baseWarning)
            details.forEach { append('\n').append(it) }
            if (remaining > 0) {
                append('\n').append(getString(R.string.files_status_upload_pending_more, remaining))
            }
        }
    }

    override val hostContext: Context
        get() = requireContext()

    override val hostCacheDir: File
        get() = requireContext().cacheDir

    override val hostLifecycleScope: LifecycleCoroutineScope
        get() = viewLifecycleOwner.lifecycleScope

    override fun isAttached(): Boolean = isAdded

    override fun string(resId: Int): String = if (isAdded) getString(resId) else ""

    override fun updateCurrentDirLabel() {
        if (view == null) return
        currentDirLabel.text = buildCurrentDirText(currentDirFile())
        currentDirLabel.maxLines = if (resources.configuration.fontScale >= LARGE_FONT_WRAP_SCALE) 2 else 1
        updateUpNavigationEnabled()
    }

    override fun prepareRemoteBrowse(createActionLabelRes: Int) {
        if (view == null) return
        setLocalActionButtonsEnabled(false)
        actionCreateButton.isEnabled = true
        actionCreateButton.text = getString(createActionLabelRes)
        actionCreateButton.contentDescription = getString(createActionLabelRes)
        updateUpNavigationEnabled()
    }

    override fun onRemoteEntriesLoaded(entries: List<BrowserEntry>) {
        allEntries.clear()
        allEntries.addAll(entries)
        renderEntries()
        restoreScrollState()
        updateStatus(getString(R.string.files_status_done), isError = false)
    }

    override fun onRemoteEntriesLoadFailed(message: String) {
        if (view == null) return
        allEntries.clear()
        displayedEntries.clear()
        adapter.clear()
        adapter.notifyDataSetChanged()
        updateStatus(message, isError = true)
    }

    override fun showOperationProgress() {
        if (view == null) return
        operationProgress.visibility = View.VISIBLE
        operationProgress.isIndeterminate = true
        operationProgress.progress = 0
    }

    override fun hideOperationProgress() {
        if (view == null) return
        operationProgress.visibility = View.GONE
    }

    override fun openDownloadedFile(
        file: File,
        displayName: String,
        isBackground: Boolean,
        transferLease: TransferCacheProtection.Lease?
    ): Boolean {
        if (view == null) return false
        updateStatus(getString(R.string.files_status_done), isError = false)
        if (isBackground) {
            openFileInBackground(file, displayName, transferLease)
            return true
        }
        val main = activity as? MainActivity ?: return false
        main.showReaderModeWithPath(file.absolutePath, transferLease)
        return true
    }

    override fun reloadEntriesAfterRemoteMutation() {
        if (view == null) return
        loadEntries()
    }

    override fun formatNetworkError(error: Throwable, protocol: NetworkProtocol): String {
        if (!isAdded) return ""
        return FilesErrorFormatter.format(
            error = error,
            protocol = protocol,
            texts = NetworkErrorTexts(
                ftpAuthFailed = getString(R.string.files_status_ftp_auth_failed),
                smbAuthFailed = getString(R.string.files_status_smb_auth_failed),
                ftpConnectionFailed = getString(R.string.files_status_ftp_connection_failed),
                smbConnectionFailed = getString(R.string.files_status_smb_connection_failed),
                defaultMessage = getString(R.string.files_status_invalid_start_path),
                inputUnavailable = getString(R.string.files_error_document_unreadable),
                permissionDenied = getString(R.string.files_error_permission_denied),
                partialUpload = getString(R.string.files_status_upload_may_be_partial)
            )
        )
    }

    internal fun openFileInBackground(
        file: File,
        displayName: String,
        transferLease: TransferCacheProtection.Lease? = null
    ) {
        val request = OpenRequest(
            source = VfsPath.LocalFile(file.absolutePath),
            fileName = displayName,
            fileType = inferType(file.name),
            versionStamp = buildLocalVersionStamp(file),
            background = true
        )

        Toast.makeText(requireContext(), getString(R.string.files_msg_opening_background, displayName), Toast.LENGTH_SHORT).show()

        val job = viewLifecycleOwner.lifecycleScope.launch {
            try {
                readerViewModel.open(request).collect { state ->
                    when (state) {
                        is OpenState.Ready -> {
                            Toast.makeText(requireContext(), getString(R.string.files_msg_opened_background_tab, displayName), Toast.LENGTH_SHORT).show()
                        }
                        is OpenState.Error -> {
                            Toast.makeText(requireContext(), getString(R.string.files_msg_open_background_error, displayName, state.error.message ?: getString(R.string.common_unknown_error)), Toast.LENGTH_SHORT).show()
                        }
                        else -> {
                            // Ignore other states
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (view != null) {
                    Toast.makeText(requireContext(), getString(R.string.files_msg_open_background_error, displayName, t.message ?: getString(R.string.common_unknown_error)), Toast.LENGTH_SHORT).show()
                }
            }
        }
        job.invokeOnCompletion { transferLease?.release() }
    }

    internal fun inferType(fileName: String): FileType = InferFileTypeUseCase.infer(fileName)

    internal fun buildLocalVersionStamp(file: File): String? {
        if (!file.exists() || !file.isFile) {
            return null
        }
        return "${file.lastModified().coerceAtLeast(0L)}:${file.length().coerceAtLeast(0L)}"
    }
}
