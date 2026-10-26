package com.html_reader

import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Activity 重建（旋转/进程回收）后，BottomNavigationView 恢复选中项不得
 * 误触发导航监听器，把 FragmentManager 已恢复的页面替换成总览页。
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ShadowEnvironmentPermissions::class])
class NavigationRecreateTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun idle(cycles: Int = 30) {
        repeat(cycles) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }

    private fun currentVisibleFragment(activity: MainActivity) =
        activity.supportFragmentManager.fragments.lastOrNull { it.isVisible && !it.isHidden }

    @Test
    fun recreateWhileInDirectory_keepsDirectoryPage() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        val root = tempFolder.newFolder("recreateRoot")
        runBlocking {
            val repo = FilesRuntime.folderSessionRepository(context)
            val id = repo.add("recreateSession", root.absolutePath)
            repo.updateCurrentDir(id, root.absolutePath)
            FilesRuntime.currentSessionStore(context).set(id)
        }

        activity.showDirectoryMode(fromFolders = true)
        controller.start().resume().visible()
        idle()

        val outState = Bundle()
        controller.saveInstanceState(outState)
        controller.pause().stop().destroy()

        val restored = Robolectric.buildActivity(MainActivity::class.java)
            .create(outState)
            .start()
            .restoreInstanceState(outState)
            .postCreate(outState)
            .resume()
            .visible()
        idle()

        val current = currentVisibleFragment(restored.get())
        assertTrue("expected restored FilesFragment, got $current", current is FilesFragment)
    }

    @Test
    fun recreateWhileReading_keepsReaderPage() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        val root = tempFolder.newFolder("readerRoot")
        val doc = File(root, "doc.mhtml").apply { writeText("<html><title>r</title></html>") }

        controller.start().resume().visible()
        idle()

        activity.showReaderModeWithPath(doc.absolutePath)
        idle()
        assertTrue(currentVisibleFragment(activity) is ReaderFragment)

        val outState = Bundle()
        controller.saveInstanceState(outState)
        controller.pause().stop().destroy()

        val restored = Robolectric.buildActivity(MainActivity::class.java)
            .create(outState)
            .start()
            .restoreInstanceState(outState)
            .postCreate(outState)
            .resume()
            .visible()
        idle()

        val current = currentVisibleFragment(restored.get())
        assertTrue("expected restored ReaderFragment, got $current", current is ReaderFragment)

        // 收尾清理共享 ReaderRuntime 中的阅读 tab，避免泄漏到同 JVM 的其他测试
        runBlocking { ReaderRuntime.viewModel(context).closeAll() }
        idle()
    }
}
