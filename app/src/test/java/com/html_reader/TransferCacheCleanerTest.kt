package com.html_reader

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TransferCacheCleanerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun clean_deletesStalePartResidueAndAgedFiles_only() = runBlocking {
        val cacheDir = tempFolder.newFolder("cache")
        val ftpDir = File(cacheDir, "ftp_open").apply { mkdirs() }
        val smbDir = File(cacheDir, "smb_open").apply { mkdirs() }
        val now = System.currentTimeMillis()
        // 陈旧 .part 残留（2 小时前）→ 删除
        val stalePart = File(ftpDir, "doc.mhtml.part-uuid").apply {
            writeText("half")
            setLastModified(now - 2 * 60 * 60 * 1000L)
        }
        // 新近 .part（正在写的传输）→ 保留
        val freshPart = File(ftpDir, "doc2.mhtml.part-uuid").apply {
            writeText("writing")
            setLastModified(now)
        }
        // 未到期正常文件 → 保留
        val freshTarget = File(ftpDir, "doc3_abc.mhtml").apply {
            writeText("ok")
            setLastModified(now)
        }
        // 到期正常文件（N 天前）→ 删除（ftp 与 smb 两个分区均覆盖）
        val agedTarget = File(ftpDir, "doc4_abc.mhtml").apply {
            writeText("old")
            setLastModified(now - 30L * 24 * 60 * 60 * 1000)
        }
        val agedSmbTarget = File(smbDir, "doc5_abc.pdf").apply {
            writeText("old")
            setLastModified(now - 30L * 24 * 60 * 60 * 1000)
        }

        TransferCacheCleaner.clean(cacheDir, daysUnused = 7)

        assertFalse(stalePart.exists())
        assertFalse(agedTarget.exists())
        assertFalse(agedSmbTarget.exists())
        assertTrue(freshPart.exists())
        assertTrue(freshTarget.exists())
    }

    @Test
    fun clean_trimsOldestFinishedFilesToMaxBytesWhileKeepingActiveParts() = runBlocking {
        val cacheDir = tempFolder.newFolder("cache_cap")
        val ftpDir = File(cacheDir, "ftp_open").apply { mkdirs() }
        val smbDir = File(cacheDir, "smb_open").apply { mkdirs() }
        val now = System.currentTimeMillis()

        val oldest = File(ftpDir, "old.mhtml").apply {
            writeBytes(ByteArray(8))
            setLastModified(now - 30_000L)
        }
        val middle = File(smbDir, "mid.mhtml").apply {
            writeBytes(ByteArray(6))
            setLastModified(now - 20_000L)
        }
        val newest = File(ftpDir, "new.mhtml").apply {
            writeBytes(ByteArray(6))
            setLastModified(now - 10_000L)
        }
        val activePart = File(smbDir, "inflight.mhtml.part-123").apply {
            writeBytes(ByteArray(20))
            setLastModified(now)
        }

        TransferCacheCleaner.clean(cacheDir, daysUnused = 7, maxBytes = 12L)

        assertFalse("oldest finished file should be trimmed first", oldest.exists())
        assertTrue(middle.exists())
        assertTrue(newest.exists())
        assertTrue("active .part file must not be trimmed by size cap", activePart.exists())
    }

    @Test
    fun clean_preservesProtectedFileExceedingMaxBytes_untilLeaseReleased() = runBlocking {
        val cacheDir = tempFolder.newFolder("cache_protected")
        val smbDir = File(cacheDir, "smb_open").apply { mkdirs() }
        val bigFile = File(smbDir, "large_doc.mhtml").apply {
            writeBytes(ByteArray(1024))
            setLastModified(System.currentTimeMillis() - 10L * 24 * 60 * 60 * 1000)
        }

        val lease = TransferCacheProtection.acquire(bigFile)
        try {
            TransferCacheCleaner.clean(cacheDir, daysUnused = 1, maxBytes = 64L)
            assertTrue("protected transfer file must survive cleanup before reader handoff", bigFile.exists())
        } finally {
            lease.release()
        }

        TransferCacheCleaner.clean(cacheDir, daysUnused = 1, maxBytes = 64L)
        assertFalse("unprotected transfer file exceeding cap should be cleaned after release", bigFile.exists())
    }

    @Test
    fun downloadSmbToLocalProtected_releasesLeaseOnFailure() = runBlocking {
        val cacheDir = tempFolder.newFolder("cache_smb_fail")
        val config = core.database.entity.NetworkConfigEntity(
            name = "nas",
            protocol = core.database.entity.enums.NetworkProtocol.SMB,
            host = "192.168.1.5",
            port = 445,
            username = "user",
            password = "secret",
            defaultPath = "/"
        )
        val failingFactory = object : com.html_reader.files.FilesTransferResourceFactory {
            override fun openFtp(
                url: java.net.URL,
                doOutput: Boolean,
                connectTimeoutMs: Int,
                readTimeoutMs: Int
            ): com.html_reader.files.FilesTransferResource = throw UnsupportedOperationException()

            override fun openSmb(
                url: String,
                context: jcifs.CIFSContext
            ): com.html_reader.files.FilesTransferResource = throw java.io.IOException("simulated disconnect")
        }

        val error = runCatching {
            com.html_reader.files.FilesTransferGateway.downloadSmbToLocalProtected(
                cacheDir = cacheDir,
                config = config,
                remotePath = "/Share/doc.mhtml",
                displayName = "doc.mhtml",
                resourceFactory = failingFactory
            )
        }.exceptionOrNull()

        assertTrue("download failure should propagate", error != null)
        assertTrue(
            "failed download must release transfer protection lease",
            TransferCacheProtection.protectedPaths().isEmpty()
        )
    }

}
