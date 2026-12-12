package com.html_reader

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 引用计数保护：保护 ftp_open / smb_open 中的中转下载文件，从原子提交前直到
 * Reader 完成打开（或取消/失败）为止，防止并发清理任务在交接窗口删掉目标文件。
 */
object TransferCacheProtection {
    class Lease internal constructor(private val key: String) {
        private val released = AtomicBoolean(false)

        fun release() {
            if (released.compareAndSet(false, true)) {
                releaseKey(key)
            }
        }
    }

    private val lock = Any()
    private val refs = mutableMapOf<String, Int>()

    fun acquire(file: File): Lease {
        val key = normalizeKey(file)
        synchronized(lock) {
            refs[key] = (refs[key] ?: 0) + 1
        }
        return Lease(key)
    }

    fun isProtected(file: File): Boolean {
        val key = normalizeKey(file)
        synchronized(lock) {
            return (refs[key] ?: 0) > 0
        }
    }

    fun deleteIfUnprotected(file: File): Boolean {
        val key = normalizeKey(file)
        synchronized(lock) {
            if ((refs[key] ?: 0) > 0) return false
            return file.delete()
        }
    }

    internal fun protectedPaths(): Set<String> = synchronized(lock) { refs.keys.toSet() }

    private fun releaseKey(key: String) {
        synchronized(lock) {
            val next = (refs[key] ?: 0) - 1
            if (next <= 0) {
                refs.remove(key)
            } else {
                refs[key] = next
            }
        }
    }

    private fun normalizeKey(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
}

/**
 * 清理 FTP/SMB 下载到 cacheDir/ftp_open 与 cacheDir/smb_open 的临时文件。
 * 这些文件仅在打开远程文件时作为中转，随后由 ReaderTabManager 复制到 app_cache，
 * 长期不清理会持续占用存储空间。
 *
 * `.part-*` 原子写中断残留按小时级阈值清理：清理任务运行时可能仍有传输在写
 * （写入期间 mtime 持续更新），只删除超过阈值未被写入的残留。
 */
object TransferCacheCleaner {
    private const val PART_SUFFIX = ".part-"
    private const val PART_STALE_MS = 60L * 60 * 1000
    internal const val DEFAULT_MAX_BYTES = 512L * 1024 * 1024

    suspend fun clean(
        cacheDir: File,
        daysUnused: Int,
        maxBytes: Long = DEFAULT_MAX_BYTES
    ) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cutoff = now - daysUnused.coerceAtLeast(1) * 86_400_000L
        val partCutoff = now - PART_STALE_MS
        val remainingFinished = mutableListOf<File>()
        for (dirName in listOf("ftp_open", "smb_open")) {
            val files = File(cacheDir, dirName).listFiles() ?: continue
            for (file in files) {
                if (!file.isFile) continue
                val isPart = file.name.contains(PART_SUFFIX)
                val stalePart = isPart && file.lastModified() < partCutoff
                if (!isPart && TransferCacheProtection.isProtected(file)) {
                    remainingFinished += file
                    continue
                }
                if (stalePart || (!isPart && file.lastModified() < cutoff)) {
                    TransferCacheProtection.deleteIfUnprotected(file)
                } else if (!isPart) {
                    remainingFinished += file
                }
            }
        }
        trimFinishedToMaxBytes(remainingFinished, maxBytes.coerceAtLeast(0L))
    }

    private fun trimFinishedToMaxBytes(files: List<File>, maxBytes: Long) {
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (TransferCacheProtection.isProtected(file)) continue
            val size = file.length()
            if (TransferCacheProtection.deleteIfUnprotected(file)) {
                total -= size
                if (total <= maxBytes) break
            }
        }
    }
}
