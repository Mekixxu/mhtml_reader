package com.html_reader

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.graphics.drawable.BitmapDrawable
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import core.common.AppError
import core.common.DefaultDispatcherProvider
import core.data.repo.HistoryRepository
import core.common.UrlCredentialSanitizer
import core.database.entity.enums.FileType
import core.reader.model.OpenRequest
import core.reader.model.OpenState
import core.reader.model.ReaderTab
import core.reader.usecase.InferFileTypeUseCase
import core.reader.pdf.PdfContentState
import core.reader.pdf.PdfReaderController
import core.reader.pdf.PdfRenderKey
import core.reader.pdf.impl.AndroidPdfReaderController
import core.reader.web.BlockingResourceWebViewClient
import core.reader.web.MeasuringWebView
import core.reader.web.NewTabLinkHandler
import core.reader.web.SafeUrlLogSummary
import core.reader.web.WebViewConfigurator
import core.reader.web.WebProgressRestoreGuard
import core.reader.web.WebProgressRestoreGate
import core.reader.web.WebProgressRestoreRequest
import core.reader.web.WebProgressRestoreResult
import core.reader.web.WebViewProgressTracker
import core.reader.web.WebGestureTakeoverState
import core.reader.web.WebProgressSamplingState
import core.reader.web.WebViewMetrics
import core.reader.web.WebViewProgressRestorer
import core.reader.web.WebViewProgressWriter
import core.reader.vm.ReaderViewModel
import core.vfs.model.VfsPath
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ReaderFragment : Fragment() {
    private lateinit var openProgress: ProgressBar
    private lateinit var statusLabel: TextView
    private lateinit var pdfPreviewImage: ImageView
    private lateinit var webPreview: WebView
    private lateinit var pdfPageInfoLabel: TextView
    private lateinit var pdfPrevButton: Button
    private lateinit var pdfNextButton: Button
    private lateinit var pdfControls: View
    private lateinit var readerViewModel: ReaderViewModel
    private lateinit var pdfReaderController: PdfReaderController
    private lateinit var historyRepository: HistoryRepository
    private lateinit var webProgressWriter: WebViewProgressWriter
    private var webProgressTracker: WebViewProgressTracker? = null
    private val webProgressSamplingState = WebProgressSamplingState()
    private val webGestureTakeover = WebGestureTakeoverState()
    private var webRestoreJob: Job? = null
    private val webProgressRestoreGate = WebProgressRestoreGate()
    private var webContentGeneration = 0L
    private var webRestoreInteractionGeneration: Long? = null
    private var activeWebTabId: String? = null
    private var activeWebTargetUrl: String? = null
    private val webTouchSlop: Float by lazy {
        ViewConfiguration.get(requireContext()).scaledTouchSlop.toFloat()
    }

    private val tabs = mutableListOf<ReaderTab>()
    private var selectedTabId: String? = null
    private var restoredContentLoaded = false
    private var opening = false
    private var pdfPageCount = 0
    private var currentPdfPageIndex = 0
    private val pdfContentState = PdfContentState()
    private var pdfLoadJob: Job? = null
    private var pdfRenderJob: Job? = null
    private var pdfExitJob: Job? = null
    private var activePdfTabId: String? = null
    private var pdfRenderRequestToken = 0L
    private val mhtmlFallbackRetriedTabIds = mutableSetOf<String>()
    private var activeWebRenderProfile: WebViewConfigurator.RenderProfile = WebViewConfigurator.RenderProfile.DEFAULT
    private val pendingTransferLease = java.util.concurrent.atomic.AtomicReference<TransferCacheProtection.Lease?>(null)

    internal fun attachTransferLease(lease: TransferCacheProtection.Lease?) {
        val previous = pendingTransferLease.getAndSet(lease)
        if (previous !== lease) {
            previous?.release()
        }
    }

    private fun releaseTransferLease() {
        pendingTransferLease.getAndSet(null)?.release()
    }

    companion object {
        private const val ARG_INITIAL_PATH = "arg_initial_path"
        private const val ARG_INITIAL_VERSION_STAMP = "arg_initial_version_stamp"
        private const val STATE_SELECTED_TAB_ID = "reader_state_selected_tab_id"

        fun newInstance(initialPath: String, initialVersionStamp: String? = null): ReaderFragment {
            return ReaderFragment().apply {
                arguments = bundleOf(
                    ARG_INITIAL_PATH to initialPath,
                    ARG_INITIAL_VERSION_STAMP to initialVersionStamp
                )
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_reader, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        openProgress = view.findViewById(R.id.reader_open_progress)
        statusLabel = view.findViewById(R.id.reader_status)
        pdfPreviewImage = view.findViewById(R.id.reader_pdf_preview)
        webPreview = view.findViewById(R.id.reader_web_preview)
        pdfPageInfoLabel = view.findViewById(R.id.reader_pdf_page_info)
        pdfPrevButton = view.findViewById(R.id.reader_pdf_prev)
        pdfNextButton = view.findViewById(R.id.reader_pdf_next)
        pdfControls = view.findViewById(R.id.reader_pdf_controls)

        val context = requireContext()
        val dispatcherProvider = DefaultDispatcherProvider()
        pdfReaderController = AndroidPdfReaderController(dispatcherProvider)
        historyRepository = ReaderRuntime.historyRepository(context)
        webProgressWriter = ReaderRuntime.webProgressWriter(context)
        readerViewModel = ReaderRuntime.viewModel(context)

        statusLabel.visibility = View.GONE
        pdfPageInfoLabel.text = getString(R.string.reader_pdf_page_template, 0, 0)
        pdfPrevButton.isEnabled = false
        pdfNextButton.isEnabled = false
        webPreview.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        WebViewConfigurator.configure(webPreview, profile = WebViewConfigurator.RenderProfile.DEFAULT)
        webPreview.setOnTouchListener { _, event ->
            handleWebPreviewTouch(event)
            // 不消费事件：点击链接、缩放、长按图片仍交给 WebView
            false
        }
        webPreview.visibility = View.GONE
        installWebLongPressHandler()
        
        selectedTabId = savedInstanceState?.getString(STATE_SELECTED_TAB_ID)
        val initialPath = arguments?.getString(ARG_INITIAL_PATH)
        val initialVersionStampArg = arguments?.getString(ARG_INITIAL_VERSION_STAMP)

        pdfPrevButton.setOnClickListener {
            if (currentPdfPageIndex <= 0) {
                return@setOnClickListener
            }
            viewLifecycleOwner.lifecycleScope.launch {
                pdfReaderController.goToPage(currentPdfPageIndex - 1)
            }
        }

        pdfNextButton.setOnClickListener {
            if (currentPdfPageIndex >= pdfPageCount - 1) {
                return@setOnClickListener
            }
            viewLifecycleOwner.lifecycleScope.launch {
                pdfReaderController.goToPage(currentPdfPageIndex + 1)
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            combine(readerViewModel.tabs, readerViewModel.currentTabId) { newTabs, tabId ->
                newTabs to tabId
            }.collect { (newTabs, tabId) ->
                tabs.clear()
                tabs.addAll(newTabs)
                val selectionChanged = tabId != selectedTabId
                val needsRestore = !restoredContentLoaded && selectedTabId != null && tabs.any { it.tabId == selectedTabId }
                if (selectionChanged) {
                    selectedTabId = tabId
                    restoredContentLoaded = true
                    loadSelectedTabContent()
                } else if (needsRestore) {
                    restoredContentLoaded = true
                    loadSelectedTabContent()
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            pdfReaderController.observePageChanges().collect { pageIndex ->
                val tabId = activePdfTabId ?: return@collect
                if (tabId != selectedTabId) return@collect
                if (tabs.none { it.tabId == tabId && it.fileType == FileType.PDF }) return@collect
                currentPdfPageIndex = pageIndex
                updatePdfPageControlState()
                schedulePdfPageRender(tabId, pageIndex, pdfContentState.generation, force = false)
            }
        }

        // Auto-open logic if initial path provided and not restored from state
        if (savedInstanceState == null && !initialPath.isNullOrBlank()) {
             val file = File(initialPath)
             when {
                 !file.exists() || !file.isFile -> {
                     releaseTransferLease()
                     setErrorState(getString(R.string.reader_file_not_found))
                 }
                 !isSupportedLocalFile(file.name) -> {
                     releaseTransferLease()
                     setErrorState(getString(R.string.reader_unsupported_file_type))
                 }
                 else -> {
                     val request = OpenRequest(
                         source = VfsPath.LocalFile(file.absolutePath),
                         fileName = file.name,
                         fileType = inferType(file.name),
                         versionStamp = initialVersionStampArg ?: buildLocalVersionStamp(file)
                     )
                     // Run on next frame to ensure UI is ready
                     view.post {
                         if (!isAdded || this.view == null) {
                             releaseTransferLease()
                             return@post
                         }
                         runOpen(request)
                     }
                 }
             }
        } else {
            releaseTransferLease()
        }
    }

    private fun runOpen(request: OpenRequest) {
        opening = true
        openProgress.visibility = View.VISIBLE
        openProgress.isIndeterminate = true
        statusLabel.visibility = View.VISIBLE
        statusLabel.text = getString(R.string.reader_status_loading)
        statusLabel.setOnClickListener(null)
        
        val job = viewLifecycleOwner.lifecycleScope.launch {
            var terminalStateReached = false
            try {
                readerViewModel.open(request).collect { state ->
                    when (state) {
                        is OpenState.Loading -> {
                            statusLabel.text = getString(R.string.reader_status_loading)
                            statusLabel.setOnClickListener(null)
                            openProgress.isIndeterminate = true
                        }
                        is OpenState.Copying -> {
                            statusLabel.setOnClickListener(null)
                            val total = state.totalBytes
                            if (total != null && total > 0L) {
                                openProgress.isIndeterminate = false
                                val percent = ((state.bytesCopied * 100L) / total).toInt().coerceIn(0, 100)
                                openProgress.max = 100
                                openProgress.progress = percent
                                statusLabel.text = getString(R.string.reader_status_copying_percent, percent)
                            } else {
                                openProgress.isIndeterminate = true
                                statusLabel.text = getString(R.string.reader_status_copying)
                            }
                        }
                        is OpenState.Ready -> {
                            terminalStateReached = true
                            // selectedTabId = state.tab.tabId // Handled by currentTabId flow
                            statusLabel.visibility = View.GONE
                            statusLabel.setOnClickListener(null)
                            openProgress.visibility = View.GONE
                            // loadSelectedTabContent() // Handled by currentTabId flow
                        }
                         is OpenState.Error -> {
                             terminalStateReached = true
                             openProgress.visibility = View.GONE
                             // 类型化错误映射为本地化文案，让用户能区分「文件超限」与「活跃缓存占满」
                             val display = when (state.error) {
                                 is AppError.CacheLimitExceeded -> getString(R.string.reader_error_cache_limit)
                                 is AppError.CacheBusy -> getString(R.string.reader_error_cache_busy)
                                 else -> getString(R.string.reader_status_error)
                             }
                             reportOpenError(display, state.error.message ?: state.error.javaClass.simpleName)
                         }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                 terminalStateReached = true
                 // 展示通用错误文案，原始异常仅落日志（避免路径/异常栈暴露到对话框）
                 reportOpenError(getString(R.string.reader_status_error), e.message ?: e.javaClass.simpleName)
            } finally {
                opening = false
                // 未到达终态说明仍处于加载/拷贝中，收起进度；不再依赖本地化文案比较
                if (!terminalStateReached && view != null) {
                     statusLabel.visibility = View.GONE
                     openProgress.visibility = View.GONE
                }
            }
        }
        job.invokeOnCompletion { releaseTransferLease() }
    }

    /**
     * 展示用户可理解的摘要（displayMsg），完整错误仅落日志（fullDetails），避免路径/异常栈暴露到对话框。
     */
    private fun reportOpenError(displayMsg: String, fullDetails: String = displayMsg) {
        Log.w("ReaderFragment", "reader_open_error details=${UrlCredentialSanitizer.sanitizeText(fullDetails)}")
        setErrorState(displayMsg)
    }

    private fun reportPdfOpenError(fullDetails: String) {
        Log.w("ReaderFragment", "reader_pdf_open_error details=${UrlCredentialSanitizer.sanitizeText(fullDetails)}")
        setErrorState(getString(R.string.reader_pdf_open_error))
    }

    /**
     * 只展示用户可理解的摘要，完整错误仅落日志，避免路径/异常栈暴露到对话框。
     */
    private fun setErrorState(displayMsg: String) {
        statusLabel.text = displayMsg
        statusLabel.visibility = View.VISIBLE
        statusLabel.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.common_error_details_title)
                .setMessage(displayMsg)
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(R.string.common_copy) { _, _ ->
                    val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = ClipData.newPlainText("Error Message", displayMsg)
                    clipboard.setPrimaryClip(clip)
                    Toast.makeText(requireContext(), getString(R.string.common_copied_to_clipboard), Toast.LENGTH_SHORT).show()
                }
                .show()
        }
    }

    private fun loadSelectedTabContent() {
        val generation = pdfContentState.beginContentLoad()
        val previousLoad = pdfLoadJob
        val previousRender = pdfRenderJob
        previousLoad?.cancel()
        pdfLoadJob = null
        previousRender?.cancel()
        pdfRenderJob = null
        activePdfTabId = null
        val exitJob = schedulePdfControllerExit(previousLoad, previousRender)

        val tab = tabs.firstOrNull { it.tabId == selectedTabId }
        if (tab == null) {
            resetPdfPreview()
            invalidateWebContent()
            webPreview.loadUrl("about:blank")
            webPreview.visibility = View.GONE
            return
        }
        if (tab.fileType == FileType.PDF) {
            loadSelectedPdfTab(tab, generation, exitJob)
            return
        }
        loadSelectedWebTab(tab)
    }

    private fun loadSelectedPdfTab(tab: ReaderTab, generation: Long, exitJob: Job?) {
        webPreview.visibility = View.GONE
        invalidateWebContent()
        webPreview.loadUrl("about:blank")
        pdfPreviewImage.visibility = View.VISIBLE
        pdfControls.visibility = View.VISIBLE

        val cachePath = tab.cacheFilePath
        if (cachePath.isNullOrBlank()) {
            resetPdfPreview()
            return
        }
        val file = File(cachePath)
        if (!file.exists() || !file.isFile) {
            resetPdfPreview()
            return
        }
        val controller = pdfReaderController
        val tabId = tab.tabId
        val lastKnownPageIndex = tab.lastKnownPageIndex
        pdfLoadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                exitJob?.join()
                if (!isCurrentPdfContent(tabId, generation)) return@launch
                controller.open(file)
                if (!isCurrentPdfContent(tabId, generation)) return@launch
                val pageCount = controller.getPageCount()
                if (!isCurrentPdfContent(tabId, generation)) return@launch
                pdfPageCount = pageCount
                val initialPage = if (lastKnownPageIndex >= 0) lastKnownPageIndex else 0
                val safeInitial = initialPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
                controller.goToPage(safeInitial)
                if (!isCurrentPdfContent(tabId, generation)) return@launch
                activePdfTabId = tabId
                currentPdfPageIndex = safeInitial
                updatePdfPageControlState()
                // 同页码的 StateFlow 不会重复发射，首次渲染必须显式触发
                schedulePdfPageRender(tabId, safeInitial, generation, force = true)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (isCurrentPdfContent(tabId, generation)) {
                    resetPdfPreview()
                    reportPdfOpenError(e.message ?: e.javaClass.simpleName)
                }
            }
        }
    }

    private fun loadSelectedWebTab(tab: ReaderTab) {
        pdfPageCount = 0
        currentPdfPageIndex = 0
        resetPdfPreview()
        pdfPreviewImage.visibility = View.GONE
        pdfControls.visibility = View.GONE
        webPreview.visibility = View.VISIBLE
        
        val cachePath = tab.cacheFilePath
        if (cachePath.isNullOrBlank()) {
            invalidateWebContent()
            webPreview.loadUrl("about:blank")
            return
        }
        val file = File(cachePath)
        if (!file.exists() || !file.isFile) {
            invalidateWebContent()
            webPreview.loadUrl("about:blank")
            val msg = getString(R.string.reader_file_not_found)
            Log.w("ReaderFragment", "reader_web_file_missing cachePath=$cachePath")
            setErrorState(msg)
            return
        }

        val targetUrl = file.toURI().toString()
        val isSameUrl = webPreview.url == targetUrl
        if (activeWebTabId == tab.tabId &&
            activeWebTargetUrl == targetUrl &&
            webProgressTracker != null
        ) {
            webProgressTracker?.startTracking()
            return
        }

        webProgressTracker?.stopAndFlush()
        webProgressTracker = null
        webRestoreJob?.cancel()
        webRestoreJob = null
        webContentGeneration++
        val contentGeneration = webContentGeneration
        webProgressSamplingState.beginContent(contentGeneration)
        webRestoreInteractionGeneration = null
        webGestureTakeover.clear()
        activeWebTabId = tab.tabId
        activeWebTargetUrl = targetUrl

        mhtmlFallbackRetriedTabIds.remove(tab.tabId)
        activeWebRenderProfile = initialRenderProfileFor(tab.fileType)
        WebViewConfigurator.configure(webPreview, profile = activeWebRenderProfile)
        bindWebViewClient(tab, targetUrl, contentGeneration)
        createWebProgressTracker(tab, file.name)

        if (isSameUrl) {
            startWebProgressRestore(tab, targetUrl, contentGeneration, loadedUrl = targetUrl)
        } else {
            webPreview.loadUrl(targetUrl)
        }
    }

    private fun bindWebViewClient(tab: ReaderTab, targetUrl: String, generation: Long) {
        webPreview.webViewClient = BlockingResourceWebViewClient(
            fileType = tab.fileType,
            allowedCacheRootPath = requireContext().cacheDir.resolve("app_cache").absolutePath,
            onOpenLinkInNewTab = NewTabLinkHandler { url ->
                if (tab.fileType == FileType.WEB) {
                    webPreview.loadUrl(url)
                } else {
                    showShort(getString(R.string.reader_external_link_blocked))
                }
            },
            onPageFinishedCallback = { loadedUrl ->
                onWebPageFinished(tab, loadedUrl, targetUrl, generation)
            }
        )
    }

    private fun createWebProgressTracker(tab: ReaderTab, fallbackTitle: String) {
        webProgressTracker = WebViewProgressTracker(
            webView = webPreview,
            sourcePathRaw = tab.sourcePathRaw,
            title = tab.title ?: fallbackTitle,
            fileType = tab.fileType,
            coroutineScope = viewLifecycleOwner.lifecycleScope,
            onSnapshot = { snapshot -> webProgressWriter.enqueue(snapshot) }
        ).also {
            it.startTracking()
        }
    }

    private fun initialRenderProfileFor(fileType: FileType): WebViewConfigurator.RenderProfile {
        return if (fileType == FileType.MHTML || fileType == FileType.HTML) {
            WebViewConfigurator.RenderProfile.MHTML_DESKTOP
        } else {
            WebViewConfigurator.RenderProfile.DEFAULT
        }
    }

    private fun onWebPageFinished(
        tab: ReaderTab,
        loadedUrl: String,
        targetUrl: String,
        generation: Long
    ) {
        val request = WebProgressRestoreRequest(tab.tabId, generation, targetUrl)
        if (!isCurrentWebRestore(request, loadedUrl)) return
        if ((tab.fileType == FileType.MHTML || tab.fileType == FileType.HTML) &&
            maybeRetryMhtmlWithFallback(tab, loadedUrl)
        ) return
        startWebProgressRestore(tab, targetUrl, generation, loadedUrl)
    }

    private fun startWebProgressRestore(
        tab: ReaderTab,
        targetUrl: String,
        generation: Long,
        loadedUrl: String
    ) {
        val request = WebProgressRestoreRequest(tab.tabId, generation, targetUrl)
        val claimed = webProgressRestoreGate.tryClaim(
            request = request,
            selectedTabId = selectedTabId,
            generation = webContentGeneration,
            currentTargetUrl = activeWebTargetUrl,
            loadedUrl = loadedUrl,
            webViewUrl = webPreview.url,
            viewAlive = view != null
        )
        if (!claimed) return
        webRestoreJob?.cancel()
        webRestoreJob = viewLifecycleOwner.lifecycleScope.launch {
            restoreWebProgress(tab, request, loadedUrl)
        }
    }

    private suspend fun restoreWebProgress(
        tab: ReaderTab,
        request: WebProgressRestoreRequest,
        loadedUrl: String
    ) {
        var result = WebProgressRestoreResult.SUPERSEDED
        try {
            webProgressWriter.awaitWrites()
            if (!isCurrentWebRestore(request, loadedUrl)) return

            val history = historyRepository.getByPath(tab.sourcePathRaw)
            if (!isCurrentWebRestore(request, loadedUrl)) return
            val progress = history?.progress ?: tab.lastKnownProgress
            result = WebViewProgressRestorer.restore(
                progress = progress,
                readMetrics = ::readWebViewMetrics,
                isCurrent = { isCurrentWebRestore(request, loadedUrl) },
                userTookControl = { webRestoreInteractionGeneration == request.generation },
                scrollTo = { webPreview.scrollTo(0, it) }
            )
            if (isCurrentWebRestore(request, loadedUrl) &&
                webProgressSamplingState.onRestoreResult(request.generation, result)
            ) webProgressTracker?.enableSampling()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            Log.w("ReaderFragment", "web_progress_restore_failed error=${error.javaClass.simpleName}")
        } finally {
            if (result != WebProgressRestoreResult.APPLIED &&
                result != WebProgressRestoreResult.USER_TOOK_CONTROL
            ) {
                webProgressRestoreGate.release(request)
            }
        }
    }

    private fun isCurrentWebRestore(
        request: WebProgressRestoreRequest,
        loadedUrl: String
    ): Boolean = WebProgressRestoreGuard.isCurrent(
        request = request,
        selectedTabId = selectedTabId,
        generation = webContentGeneration,
        currentTargetUrl = activeWebTargetUrl,
        loadedUrl = loadedUrl,
        viewAlive = view != null
    ) && webPreview.url?.startsWith(request.targetUrl) == true

    @Suppress("DEPRECATION")
    private fun readWebViewMetrics(): WebViewMetrics = WebViewMetrics(
        contentHeightPx = webPreview.contentHeight.toFloat(),
        viewportHeightPx = webPreview.height.toFloat(),
        scale = webPreview.scale,
        scrollY = webPreview.scrollY
    )

    /**
     * 触摸序列驱动的「有效手势接管」判定，接入生产 OnTouchListener。
     * 只有超过 touchSlop 且当前内容尺寸有效的拖动才停止自动定位并放行采样，
     * 轻触、抖动、长按、缩放都不会误判。
     */
    private fun handleWebPreviewTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN ->
                webGestureTakeover.onDown(event.x, event.y, webContentGeneration)
            MotionEvent.ACTION_POINTER_DOWN -> webGestureTakeover.onMultiTouch()
            MotionEvent.ACTION_MOVE -> {
                val intentionalDrag = webGestureTakeover.onMove(
                    x = event.x,
                    y = event.y,
                    generation = webContentGeneration,
                    touchSlop = webTouchSlop,
                    hasValidContentExtent = readWebViewMetrics().maxScrollY != null,
                    pointerCount = event.pointerCount
                )
                if (intentionalDrag) markCurrentWebContentTakenOver()
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> webGestureTakeover.clear()
        }
    }

    private fun markCurrentWebContentTakenOver() {
        webRestoreInteractionGeneration = webContentGeneration
        if (webProgressSamplingState.onRestoreResult(
                webContentGeneration,
                WebProgressRestoreResult.USER_TOOK_CONTROL
            )
        ) webProgressTracker?.enableSampling()
    }

    private fun maybeRetryMhtmlWithFallback(tab: ReaderTab, loadedUrl: String): Boolean {
        if (activeWebRenderProfile != WebViewConfigurator.RenderProfile.MHTML_DESKTOP) {
            return false
        }
        if (mhtmlFallbackRetriedTabIds.contains(tab.tabId)) {
            return false
        }
        val viewWidth = webPreview.width
        if (viewWidth <= 0) {
            return false
        }
        if (selectedTabId != tab.tabId) {
            return false
        }
        val contentWidthPx = (webPreview as? MeasuringWebView)?.contentWidthPxScaled()?.toFloat()
            ?: return false
        if (contentWidthPx <= 0f) return false
        val narrow = contentWidthPx < viewWidth * 0.72f
        Log.d(
            "ReaderFragment",
            "mhtml_layout_check tab=${tab.tabId} viewWidth=$viewWidth contentWidthPx=$contentWidthPx narrow=$narrow profile=$activeWebRenderProfile"
        )
        if (!narrow) {
            return false
        }
        mhtmlFallbackRetriedTabIds.add(tab.tabId)
        webRestoreJob?.cancel()
        webRestoreJob = null
        webContentGeneration++
        webProgressSamplingState.beginContent(webContentGeneration)
        webRestoreInteractionGeneration = null
        webGestureTakeover.clear()
        webProgressTracker?.pauseForRestore()
        activeWebRenderProfile = WebViewConfigurator.RenderProfile.MHTML_FALLBACK
        WebViewConfigurator.configure(webPreview, profile = activeWebRenderProfile)
        bindWebViewClient(tab, activeWebTargetUrl ?: loadedUrl, webContentGeneration)
        Log.d(
            "ReaderFragment",
            "mhtml_layout_fallback_reload tab=${tab.tabId} ${SafeUrlLogSummary.summarize(loadedUrl)}"
        )
        webPreview.reload()
        return true
    }

    private fun invalidateWebContent() {
        webRestoreJob?.cancel()
        webRestoreJob = null
        webContentGeneration++
        webProgressSamplingState.beginContent(webContentGeneration)
        webRestoreInteractionGeneration = null
        webGestureTakeover.clear()
        activeWebTabId = null
        activeWebTargetUrl = null
        webProgressTracker?.stopAndFlush()
        webProgressTracker = null
    }

    private fun schedulePdfPageRender(tabId: String, pageIndex: Int, generation: Long, force: Boolean) {
        if (view == null || !isCurrentPdfContent(tabId, generation)) return
        val key = PdfRenderKey(tabId, pageIndex)
        if (!pdfContentState.shouldSchedule(key, force)) return
        val width = if (pdfPreviewImage.width > 0) {
            pdfPreviewImage.width
        } else {
            resources.displayMetrics.widthPixels - 24
        }
        val controller = pdfReaderController
        val requestToken = ++pdfRenderRequestToken
        pdfRenderJob?.cancel()
        pdfContentState.markPending(key)
        pdfRenderJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val bitmap = controller.renderPage(pageIndex, width)
                if (!isCurrentPdfContent(tabId, generation) || pageIndex != currentPdfPageIndex) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    return@launch
                }
                val previous = (pdfPreviewImage.drawable as? BitmapDrawable)?.bitmap
                pdfPreviewImage.setImageBitmap(bitmap)
                if (previous != null && previous !== bitmap && !previous.isRecycled) {
                    previous.recycle()
                }
                pdfContentState.markApplied(key)
                recordPdfProgress(tabId, pageIndex)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (isCurrentPdfContent(tabId, generation) && pageIndex == currentPdfPageIndex) {
                    reportPdfOpenError(e.message ?: e.javaClass.simpleName)
                }
            } finally {
                if (requestToken == pdfRenderRequestToken) {
                    pdfContentState.clearPending()
                }
            }
        }
    }

    private suspend fun recordPdfProgress(tabId: String, pageIndex: Int) {
        val tab = tabs.firstOrNull { it.tabId == tabId && it.fileType == FileType.PDF } ?: return
        if (tabId != selectedTabId || pdfPageCount <= 0) return
        val denominator = (pdfPageCount - 1).coerceAtLeast(1)
        val progress = (pageIndex.toFloat() / denominator).coerceIn(0f, 1f)
        historyRepository.updateProgress(tab.sourcePathRaw, progress, pageIndex)
    }

    private fun isCurrentPdfContent(tabId: String, generation: Long): Boolean =
        pdfContentState.isCurrent(generation) &&
            selectedTabId == tabId &&
            view != null &&
            tabs.any { it.tabId == tabId && it.fileType == FileType.PDF }

    private fun schedulePdfControllerExit(previousLoad: Job?, previousRender: Job?): Job? {
        if (!::pdfReaderController.isInitialized) return pdfExitJob
        val exitJob = ReaderRuntime.closePdfControllerAfter(
            previous = pdfExitJob,
            controller = pdfReaderController,
            pendingJobs = listOfNotNull(previousLoad, previousRender).distinct()
        )
        pdfExitJob = exitJob
        return exitJob
    }

    private fun resetPdfPreview() {
        pdfPageCount = 0
        currentPdfPageIndex = 0
        clearPdfPreviewImage()
        updatePdfPageControlState()
    }

    private fun clearPdfPreviewImage() {
        val bitmap = (pdfPreviewImage.drawable as? BitmapDrawable)?.bitmap
        pdfPreviewImage.setImageDrawable(null)
        if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
    }

    private fun updatePdfPageControlState() {
        val hasPdf = pdfPageCount > 0
        pdfPrevButton.isEnabled = hasPdf && currentPdfPageIndex > 0
        pdfNextButton.isEnabled = hasPdf && currentPdfPageIndex < pdfPageCount - 1
        val shownPage = if (hasPdf) currentPdfPageIndex + 1 else 0
        val total = if (hasPdf) pdfPageCount else 0
        pdfPageInfoLabel.text = getString(R.string.reader_pdf_page_template, shownPage, total)
    }

    private fun inferType(fileName: String): FileType = InferFileTypeUseCase.infer(fileName)

    private fun isSupportedLocalFile(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext == "pdf" || ext == "mhtml" || ext == "mht"
    }

    private fun buildLocalVersionStamp(file: File): String? {
        if (!file.exists() || !file.isFile) {
            return null
        }
        return "${file.lastModified().coerceAtLeast(0L)}:${file.length().coerceAtLeast(0L)}"
    }

    private fun showShort(message: String) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    private fun installWebLongPressHandler() {
        webPreview.setOnLongClickListener {
            when (val hitType = webPreview.hitTestResult.type) {
                WebView.HitTestResult.IMAGE_TYPE,
                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                    val imageSource = webPreview.hitTestResult.extra
                    if (imageSource.isNullOrBlank()) {
                        return@setOnLongClickListener false
                    }
                    showImageActions(imageSource)
                    true
                }
                WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                    val linkUrl = webPreview.hitTestResult.extra
                    // 仅对绝对 http/https 链接提供外部打开；相对链接/页内锚点不处理
                    if (linkUrl.isNullOrBlank() || !isExternalHttpLink(linkUrl)) {
                        return@setOnLongClickListener false
                    }
                    showLinkActions(linkUrl)
                    true
                }
                else -> {
                    Log.d("ReaderFragment", "web_long_press_unhandled type=$hitType")
                    false
                }
            }
        }
    }

    private fun isExternalHttpLink(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    private fun showLinkActions(linkUrl: String) {
        AlertDialog.Builder(requireContext())
            .setItems(arrayOf(getString(R.string.reader_open_in_browser_action))) { _, which ->
                if (which != 0) {
                    return@setItems
                }
                openInDefaultBrowser(linkUrl)
            }
            .show()
    }

    private fun openInDefaultBrowser(linkUrl: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(linkUrl)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Log.w("ReaderFragment", "open_in_browser_failed cause=${e.javaClass.simpleName} ${SafeUrlLogSummary.summarize(linkUrl)}")
            showShort(getString(R.string.reader_open_in_browser_failed))
        }
    }

    private fun showImageActions(imageSource: String) {
        val allowNetwork = tabs.firstOrNull { it.tabId == selectedTabId }?.fileType == FileType.WEB
        val errorTexts = ImageSaveErrorTexts(
            failed = getString(R.string.reader_save_image_failed),
            unsupportedSource = getString(R.string.reader_save_image_unsupported_source),
            invalidDataUrl = getString(R.string.reader_save_image_invalid_data_url),
            emptyData = getString(R.string.reader_save_image_empty_data),
            tooLarge = "Image too large"
        )
        AlertDialog.Builder(requireContext())
            .setItems(arrayOf(getString(R.string.reader_save_image_action))) { _, which ->
                if (which != 0) return@setItems
                val appContext = requireContext().applicationContext
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val payload = withContext(Dispatchers.IO) {
                            ReaderImagePayloadResolver.resolve(imageSource, allowNetwork, errorTexts)
                        }
                        withContext(Dispatchers.IO) {
                            saveImagePayload(appContext, payload, errorTexts.failed)
                        }
                        if (isAdded && view != null) {
                            showShort(getString(R.string.reader_save_image_success, payload.fileName))
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(
                            "ReaderFragment",
                            "save_image_failed details=${UrlCredentialSanitizer.sanitizeText(t.message.orEmpty())}"
                        )
                        if (isAdded && view != null) {
                            val reason = when (t) {
                                is IllegalArgumentException, is IllegalStateException ->
                                    UrlCredentialSanitizer.sanitizeText(t.message.orEmpty()).ifBlank { errorTexts.failed }
                                else -> errorTexts.failed
                            }
                            val display = if (reason == errorTexts.failed) {
                                errorTexts.failed
                            } else {
                                getString(R.string.reader_save_image_failed_reason, reason)
                            }
                            showShort(display)
                        }
                    }
                }
            }
            .show()
    }

    private fun saveImagePayload(context: Context, payload: ImagePayload, failureMessage: String) {
        val resolver = context.contentResolver
        val contentValues = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, payload.fileName)
            put(MediaStore.Images.Media.MIME_TYPE, payload.mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/MHTMLReader")
        }
        val itemUri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
            ?: throw IllegalStateException(failureMessage)
        try {
            resolver.openOutputStream(itemUri)?.use { outputStream ->
                outputStream.write(payload.bytes)
            } ?: throw IllegalStateException(failureMessage)
        } catch (error: Exception) {
            resolver.delete(itemUri, null, null)
            throw error
        }
    }

    override fun onResume() {
        super.onResume()
        if (::webPreview.isInitialized) {
            webPreview.onResume()
        }
        webProgressTracker?.startTracking()
        if (webProgressSamplingState.onResume(webContentGeneration)) {
            webProgressTracker?.enableSampling()
        }
    }

    override fun onPause() {
        super.onPause()
        webProgressSamplingState.onPause()
        webProgressTracker?.stopTracking()
        if (::webPreview.isInitialized) {
            webPreview.onPause()
        }
    }

    override fun onDestroyView() {
        val previousLoad = pdfLoadJob
        val previousRender = pdfRenderJob
        previousLoad?.cancel()
        pdfLoadJob = null
        previousRender?.cancel()
        pdfRenderJob = null
        pdfRenderRequestToken += 1
        pdfContentState.invalidate()
        activePdfTabId = null
        if (::pdfPreviewImage.isInitialized) {
            clearPdfPreviewImage()
        }
        if (::pdfReaderController.isInitialized) {
            // Fragment 销毁后由应用级任务等待旧 load/render，再关闭捕获的 controller。
            schedulePdfControllerExit(previousLoad, previousRender)
        }
        invalidateWebContent()
        webPreview.webViewClient = WebViewClient()
        webPreview.setOnTouchListener(null)
        webPreview.setOnLongClickListener(null)
        webPreview.stopLoading()
        (webPreview.parent as? ViewGroup)?.removeView(webPreview)
        webPreview.destroy()
        releaseTransferLease()
        super.onDestroyView()
    }

    override fun onDestroy() {
        releaseTransferLease()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_SELECTED_TAB_ID, selectedTabId)
        super.onSaveInstanceState(outState)
    }
}
