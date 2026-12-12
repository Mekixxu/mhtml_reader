package core.cache

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 缓存删除中转目录（sibling `<cacheRoot>_trash`）的统一管理与恢复。
 *
 * [TabCacheRegistry] 在保护锁内仅做目录改名移入 trash，递归删除在锁外执行。
 * 若进程中途死亡或递归删除失败，残留目录会留在 trash 中；此处提供：
 * - [markInFlight] / [unmarkInFlight] / [isInFlight]：避免并发回收与正在删除的线程重复操作同一目录。
 * - [sweep]：启动与维护时清扫非在途残留，并在目录为空时移除 trash 根目录。
 */
internal object CacheTrash {
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    fun trashRoot(cacheRoot: File): File? =
        cacheRoot.parentFile?.let { File(it, "${cacheRoot.name}_trash") }

    fun markInFlight(dir: File): String {
        val key = normalizeKey(dir)
        inFlight.add(key)
        return key
    }

    fun unmarkInFlight(key: String) {
        inFlight.remove(key)
    }

    fun isInFlight(dir: File): Boolean = inFlight.contains(normalizeKey(dir))

    fun sweep(cacheRoot: File) {
        val root = trashRoot(cacheRoot) ?: return
        if (!root.exists()) return
        root.listFiles()?.forEach { entry ->
            if (!isInFlight(entry)) {
                entry.deleteRecursively()
            }
        }
        if (root.listFiles()?.isEmpty() == true) {
            root.delete()
        }
    }

    private fun normalizeKey(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
}
