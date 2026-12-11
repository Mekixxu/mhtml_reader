package core.fileops.usecase

import core.vfs.IFileSystem
import core.vfs.model.VfsPath
import core.fileops.model.ConflictStrategy
import core.fileops.util.NameConflictResolver
import core.common.DispatcherProvider
import core.fileops.model.FileOpState
import kotlinx.coroutines.withContext

/**
 * Move流程。支持冲突命名，跨目录move时自动退级为copy+delete。
 */
class MoveUseCase(
    private val fileSystem: IFileSystem,
    private val nameResolver: NameConflictResolver,
    private val dispatcherProvider: DispatcherProvider
) {
    suspend fun move(
        from: VfsPath,
        toDir: VfsPath,
        strategy: ConflictStrategy,
        emit: suspend (FileOpState) -> Unit
    ) {
        emit(FileOpState.Progress(0L, -1L))
        val moved = withContext(dispatcherProvider.io) {
            val sourceName = extractName(from)
            val resolvedPath = nameResolver.resolve(toDir, sourceName, strategy)
            val defaultTarget = core.fileops.util.FileNameUtils.childPath(toDir, sourceName)
            // 冲突时直接移动到解析后的目标名，避免先覆盖默认名再改名导致数据丢失
            if (resolvedPath.raw == defaultTarget.raw) {
                fileSystem.move(from, toDir).getOrElse { throw it }
            } else {
                fileSystem.moveTo(from, resolvedPath).getOrElse { throw it }
            }
        }
        emit(FileOpState.Progress(1L, 1L))
        emit(FileOpState.Success(moved))
    }

    private fun extractName(path: VfsPath): String =
        path.raw.replace('\\', '/').substringAfterLast('/').ifBlank { "file" }
}
