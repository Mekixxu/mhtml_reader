package com.html_reader

import android.os.Bundle
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.activity.OnBackPressedCallback
import com.google.android.material.bottomnavigation.BottomNavigationView
import java.io.File
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var bottomNav: BottomNavigationView
    private val settingsPrefsName = "app_settings"
    private val themeModeKey = "theme_mode"
    private var lastReaderTag: String? = null
    private var isProgrammaticSelection = false
    private lateinit var backPressedCallback: OnBackPressedCallback
    private var pendingNavigation: (() -> Unit)? = null
    private var pendingTransferLease: TransferCacheProtection.Lease? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        val mode = getSharedPreferences(settingsPrefsName, MODE_PRIVATE)
            .getInt(themeModeKey, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        AppCompatDelegate.setDefaultNightMode(mode)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        lastReaderTag = savedInstanceState?.getString(STATE_LAST_READER_TAG)
        setupWindowInsets()
        setupBackNavigation()
        if (savedInstanceState == null) {
            showHomeRoot()
        } else {
            syncBackCallbackState()
        }
        setupBottomNavigation()
    }

    override fun onResumeFragments() {
        super.onResumeFragments()
        val action = pendingNavigation
        pendingNavigation = null
        pendingTransferLease = null
        action?.invoke()
        syncBackCallbackState()
    }

    override fun onDestroy() {
        pendingTransferLease?.release()
        pendingTransferLease = null
        pendingNavigation = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_LAST_READER_TAG, lastReaderTag)
        super.onSaveInstanceState(outState)
    }

    private fun setupWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main_root)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, 0)
            insets
        }
        bottomNav = findViewById(R.id.main_bottom_nav)
        ViewCompat.setOnApplyWindowInsetsListener(bottomNav) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, systemBars.bottom)
            insets
        }
    }

    private fun setupBackNavigation() {
        backPressedCallback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackNavigation()
            }
        }
        onBackPressedDispatcher.addCallback(this, backPressedCallback)
    }

    private fun handleBackNavigation() {
        val current = getCurrentVisibleFragment()
        if (current is FilesFragment) {
            if (!current.navigateUp()) {
                showOverview(FoldersOverviewFragment(), "folders_overview")
            }
            return
        }
        if (current is ReaderFragment) {
            showOverview(TabsOverviewFragment(), "tabs_overview")
            return
        }
        val currentTag = current?.tag
        if (currentTag == "favorites_page" || currentTag == "recents_page") {
            showHomeRoot()
            return
        }
        if (current is FoldersOverviewFragment || current is TabsOverviewFragment || current is MoreFragment) {
            bottomNav.selectedItemId = R.id.nav_home
            return
        }
        // 兜底：若在首页触发，交回系统默认返回；下次切页或恢复前台时会重新同步 enabled 状态
        backPressedCallback.isEnabled = false
        onBackPressedDispatcher.onBackPressed()
    }

    private fun setupBottomNavigation() {
        bottomNav.setOnItemSelectedListener { item ->
            if (isProgrammaticSelection) {
                return@setOnItemSelectedListener true
            }
            handleBottomNavSelected(item.itemId)
            true
        }
        bottomNav.setOnItemReselectedListener { item ->
            handleBottomNavReselected(item.itemId)
        }
    }

    private fun handleBottomNavSelected(itemId: Int) {
        when (itemId) {
            R.id.nav_home -> showHomeRoot()
            R.id.nav_files -> {
                // Tabs 底部标签存在阅读页与标签列表两种可见状态，都视为阅读来源，
                // 切到 Folders 时回到上次打开的目录页；重按 Folders 仍可进入会话列表
                val current = getCurrentVisibleFragment()
                if (current is ReaderFragment || current is TabsOverviewFragment) {
                    showDirectoryMode(fromFolders = true)
                } else {
                    showOverview(FoldersOverviewFragment(), "folders_overview")
                }
            }
            R.id.nav_reader -> {
                if (lastReaderTag == "reader_mode") {
                    showContent(ReaderFragment(), "reader_mode")
                } else {
                    showOverview(TabsOverviewFragment(), "tabs_overview")
                }
            }
            R.id.nav_more -> showOverview(MoreFragment(), "more_overview")
        }
    }

    private fun handleBottomNavReselected(itemId: Int) {
        when (itemId) {
            R.id.nav_files -> {
                val current = getCurrentVisibleFragment()
                if (current is FoldersOverviewFragment) {
                    when {
                        supportFragmentManager.findFragmentByTag("directory_mode_folders") != null ->
                            switchFragment("directory_mode_folders", { FilesFragment() }, forceReplace = false)
                        supportFragmentManager.findFragmentByTag("directory_mode") != null ->
                            switchFragment("directory_mode", { FilesFragment() }, forceReplace = false)
                        else -> showContent(FilesFragment(), "directory_mode_folders")
                    }
                } else {
                    showOverview(FoldersOverviewFragment(), "folders_overview")
                }
            }
            R.id.nav_reader -> {
                val current = getCurrentVisibleFragment()
                if (current is TabsOverviewFragment) {
                    if (supportFragmentManager.findFragmentByTag("reader_mode") != null) {
                        switchFragment("reader_mode", { ReaderFragment() }, forceReplace = false)
                    } else {
                        showContent(ReaderFragment(), "reader_mode")
                    }
                } else {
                    showOverview(TabsOverviewFragment(), "tabs_overview")
                }
            }
            R.id.nav_home -> showHomeRoot()
        }
    }

    private fun showHomeRoot() {
        if (!supportFragmentManager.isStateSaved) {
            supportFragmentManager.popBackStack(null, androidx.fragment.app.FragmentManager.POP_BACK_STACK_INCLUSIVE)
        }
        val current = getCurrentVisibleFragment()
        if (current is HomeFragment) {
            syncBottomNavSelection()
            syncBackCallbackState()
            return
        }
        switchFragment("home_root", { HomeFragment() }, forceReplace = false)
    }

    private fun showOverview(fragment: Fragment, tag: String) {
        if (tag == "tabs_overview") {
            lastReaderTag = tag
        }
        val currentTag = getCurrentVisibleFragment()?.tag
        if (currentTag == tag) {
            syncBottomNavSelection()
            return
        }
        switchFragment(tag, { fragment }, forceReplace = false)
    }

    fun showFavoritesPage() {
        switchFragment("favorites_page", { FavoritesFragment() }, forceReplace = true)
    }

    fun showDirectoryMode(fromFolders: Boolean = false) {
        val tag = if (fromFolders) "directory_mode_folders" else "directory_mode"
        switchFragment(tag, { FilesFragment() }, forceReplace = false)
    }

    fun showDirectoryModeWithPath(path: String, fromFolders: Boolean = false) {
        val tag = if (fromFolders) "directory_mode_folders" else "directory_mode"
        switchFragment(tag, { FilesFragment.newInstanceForPath(path) }, forceReplace = true)
    }

    fun showDirectoryModeWithSafTree(treeUri: String, fromFolders: Boolean = false) {
        val tag = if (fromFolders) "directory_mode_folders" else "directory_mode"
        switchFragment(tag, { FilesFragment.newInstanceForSafTree(treeUri) }, forceReplace = true)
    }

    fun showDirectoryModeWithNetwork(networkConfigId: Long, fromFolders: Boolean = false) {
        val tag = if (fromFolders) "directory_mode_folders" else "directory_mode"
        switchFragment(tag, { FilesFragment.newInstance(networkConfigId) }, forceReplace = true)
    }

    fun showDirectoryModeWithNetworkPath(networkConfigId: Long, startPath: String, fromFolders: Boolean = false) {
        val tag = if (fromFolders) "directory_mode_folders" else "directory_mode"
        switchFragment(tag, { FilesFragment.newInstanceForNetworkPath(networkConfigId, startPath) }, forceReplace = true)
    }

    fun showReaderMode() {
        lastReaderTag = "reader_mode"
        switchFragment("reader_mode", { ReaderFragment() }, forceReplace = false)
    }

    fun showReaderModeWithPath(path: String, transferLease: TransferCacheProtection.Lease? = null) {
        val readerViewModel = ReaderRuntime.viewModel(this)
        val normalized = normalizePathKey(path)
        val versionStamp = buildLocalVersionStamp(path)
        val existing = readerViewModel.tabs.value.firstOrNull {
            normalizePathKey(it.sourcePathRaw) == normalized && it.versionStamp == versionStamp
        }
        if (existing != null) {
            transferLease?.release()
            lifecycleScope.launch {
                readerViewModel.switchTo(existing.tabId)
            }
            lastReaderTag = "reader_mode"
            switchFragment("reader_mode", { ReaderFragment() }, forceReplace = false)
            Toast.makeText(this, R.string.reader_file_already_open, Toast.LENGTH_SHORT).show()
            return
        }
        lastReaderTag = "reader_mode"
        switchFragment(
            tag = "reader_mode",
            create = { ReaderFragment.newInstance(path, versionStamp).apply { attachTransferLease(transferLease) } },
            forceReplace = true,
            pendingLease = transferLease
        )
    }

    fun showMorePage() {
        showOverview(MoreFragment(), "more_overview")
    }

    fun showRecentsPage() {
        switchFragment("recents_page", { RecentsFragment() }, forceReplace = true)
    }

    private fun showContent(fragment: Fragment, tag: String) {
        switchFragment(tag, { fragment }, forceReplace = false)
    }

    /**
     * 统一使用 replace 单容器切换页面：只保留当前可见 Fragment 处于 RESUMED，
     * 避免 hide/show 让隐藏页常驻并继续收集 Flow。
     * 各页面自身状态已通过 ReaderRuntime/FilesRuntime/Preferences 持久化，
     * 重建后按 tag 恢复；forceReplace 用于同一 tag 需要重新加载参数的场景。
     */
    private fun switchFragment(
        tag: String,
        create: () -> Fragment,
        forceReplace: Boolean = false,
        pendingLease: TransferCacheProtection.Lease? = null
    ) {
        val fm = supportFragmentManager
        if (fm.isStateSaved) {
            if (pendingTransferLease !== pendingLease) {
                pendingTransferLease?.release()
            }
            pendingTransferLease = pendingLease
            pendingNavigation = { switchFragment(tag, create, forceReplace, pendingLease) }
            return
        }
        if (pendingTransferLease !== pendingLease) {
            pendingTransferLease?.release()
        }
        pendingTransferLease = null
        pendingNavigation = null
        val current = getCurrentVisibleFragment()
        if (!forceReplace && current?.tag == tag) {
            pendingLease?.release()
            syncBottomNavSelection(tag)
            syncBackCallbackState()
            return
        }

        val target = if (forceReplace) create() else (fm.findFragmentByTag(tag) ?: create())
        // commitNow 保证 getCurrentVisibleFragment/高亮与返回键判断同步，避免快速点击竞态
        fm.beginTransaction()
            .replace(R.id.main_content, target, tag)
            .commitNow()
        syncBottomNavSelection(tag)
        syncBackCallbackState()
    }

    private fun syncBackCallbackState() {
        if (!::backPressedCallback.isInitialized) return
        backPressedCallback.isEnabled = getCurrentVisibleFragment() !is HomeFragment
    }

    private fun syncBottomNavSelection(explicitTag: String? = null) {
        val current = getCurrentVisibleFragment()
        val tag = explicitTag ?: current?.tag
        val itemId = when {
            tag == "directory_mode_folders" || tag == "directory_mode" || tag == "folders_overview" -> R.id.nav_files
            current is FoldersOverviewFragment -> R.id.nav_files
            tag == "reader_mode" || tag == "tabs_overview" || current is TabsOverviewFragment -> R.id.nav_reader
            tag == "more_overview" || current is MoreFragment -> R.id.nav_more
            else -> R.id.nav_home
        }
        if (bottomNav.selectedItemId != itemId) {
            isProgrammaticSelection = true
            bottomNav.selectedItemId = itemId
            isProgrammaticSelection = false
        }
    }

    private fun getCurrentVisibleFragment(): Fragment? {
        return supportFragmentManager.fragments.lastOrNull { it.isVisible && !it.isHidden }
    }

    private fun normalizePathKey(path: String): String {
        return runCatching { File(path).canonicalPath }.getOrDefault(File(path).absolutePath)
    }

    private fun buildLocalVersionStamp(path: String): String? {
        val file = File(path)
        if (!file.exists() || !file.isFile) {
            return null
        }
        return "${file.lastModified().coerceAtLeast(0L)}:${file.length().coerceAtLeast(0L)}"
    }

    private companion object {
        const val STATE_LAST_READER_TAG = "main_state_last_reader_tag"
    }
}
