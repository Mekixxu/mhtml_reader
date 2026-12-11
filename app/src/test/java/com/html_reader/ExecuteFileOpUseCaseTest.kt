package com.html_reader

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import core.common.DefaultDispatcherProvider
import core.fileops.model.ConflictStrategy
import core.fileops.model.FileOpRequest
import core.fileops.model.FileOpState
import core.fileops.usecase.ExecuteFileOpUseCase
import core.fileops.util.NameConflictResolver
import core.vfs.local.LocalFileSystem
import core.vfs.model.VfsPath
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ExecuteFileOpUseCaseTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var fileSystem: LocalFileSystem
    private lateinit var useCase: ExecuteFileOpUseCase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dispatchers = DefaultDispatcherProvider()
        fileSystem = LocalFileSystem(context, dispatchers)
        useCase = ExecuteFileOpUseCase(
            fileSystem = fileSystem,
            nameResolver = NameConflictResolver(fileSystem, dispatchers),
            dispatcherProvider = dispatchers
        )
    }

    @Test
    fun execute_delete_collectedOnDifferentDispatcher_emitsSuccessWithoutFlowInvariantError() =
        runBlocking(Dispatchers.Unconfined) {
            val target = File(tempFolder.newFolder("del"), "doc.mhtml").apply { writeText("hello") }

            val states = useCase.execute(
                FileOpRequest.Delete(VfsPath.LocalFile(target.absolutePath), recursive = true)
            ).toList()

            assertFalse("must not emit Error: $states", states.any { it is FileOpState.Error })
            assertTrue(states.first() is FileOpState.Started)
            assertTrue(states.last() is FileOpState.Success)
            assertFalse(target.exists())
        }

    @Test
    fun execute_copy_collectedOnDifferentDispatcher_emitsSuccessWithoutFlowInvariantError() =
        runBlocking(Dispatchers.Unconfined) {
            val srcDir = tempFolder.newFolder("copySrc")
            val dstDir = tempFolder.newFolder("copyDst")
            val src = File(srcDir, "a.mhtml").apply { writeText("payload") }

            val states = useCase.execute(
                FileOpRequest.Copy(
                    from = VfsPath.LocalFile(src.absolutePath),
                    toDir = VfsPath.LocalFile(dstDir.absolutePath),
                    conflict = ConflictStrategy.AUTO_RENAME
                )
            ).toList()

            assertFalse("must not emit Error: $states", states.any { it is FileOpState.Error })
            assertTrue(states.last() is FileOpState.Success)
            assertEquals("payload", File(dstDir, "a.mhtml").readText())
        }

    @Test
    fun execute_move_collectedOnDifferentDispatcher_emitsSuccessWithoutFlowInvariantError() =
        runBlocking(Dispatchers.Unconfined) {
            val srcDir = tempFolder.newFolder("moveSrc")
            val dstDir = tempFolder.newFolder("moveDst")
            val src = File(srcDir, "b.mhtml").apply { writeText("moved") }

            val states = useCase.execute(
                FileOpRequest.Move(
                    from = VfsPath.LocalFile(src.absolutePath),
                    toDir = VfsPath.LocalFile(dstDir.absolutePath),
                    conflict = ConflictStrategy.AUTO_RENAME
                )
            ).toList()

            assertFalse("must not emit Error: $states", states.any { it is FileOpState.Error })
            assertTrue(states.last() is FileOpState.Success)
            assertFalse(src.exists())
            assertEquals("moved", File(dstDir, "b.mhtml").readText())
        }

    @Test
    fun execute_deleteDirectoryWithSymlink_doesNotDeleteOutsideTarget() =
        runBlocking(Dispatchers.Unconfined) {
            val outsideDir = tempFolder.newFolder("outside")
            val outsideFile = File(outsideDir, "precious.mhtml").apply { writeText("keep") }
            val containerDir = tempFolder.newFolder("container")
            val symlinkPath = File(containerDir, "link_out").toPath()
            val symlinkCreated = runCatching {
                Files.createSymbolicLink(symlinkPath, outsideDir.toPath())
                true
            }.getOrDefault(false)
            Assume.assumeTrue("OS does not permit symlink creation in test environment", symlinkCreated)

            val states = useCase.execute(
                FileOpRequest.Delete(VfsPath.LocalFile(containerDir.absolutePath), recursive = true)
            ).toList()

            assertTrue(states.last() is FileOpState.Success)
            assertFalse(containerDir.exists())
            assertTrue("outside file must not be deleted via symlink", outsideFile.exists())
        }
}
