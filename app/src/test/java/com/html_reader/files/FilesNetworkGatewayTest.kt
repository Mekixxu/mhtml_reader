package com.html_reader.files

import core.database.entity.NetworkConfigEntity
import core.database.entity.enums.NetworkProtocol
import jcifs.smb.SmbFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilesNetworkGatewayTest {

    @Test
    fun normalizeFtpPath_handlesMissingLeadingSlashAndDuplicateSlashes() {
        assertEquals("/docs/a.txt", FilesNetworkGateway.normalizeFtpPath("docs//a.txt"))
        assertEquals("/", FilesNetworkGateway.normalizeFtpPath("  "))
    }

    @Test
    fun joinFtpPath_handlesParentAndChildSlashCombinations() {
        assertEquals("/docs/a.txt", FilesNetworkGateway.joinFtpPath("/docs/", "/a.txt"))
        assertEquals("/docs/a.txt", FilesNetworkGateway.joinFtpPath("/docs", "a.txt"))
    }

    @Test
    fun ftpParentPath_handlesRootAndLeaf() {
        assertEquals("/docs", FilesNetworkGateway.ftpParentPath("/docs/a.txt"))
        assertEquals("/", FilesNetworkGateway.ftpParentPath("/a.txt"))
        assertEquals("/", FilesNetworkGateway.ftpParentPath("/"))
    }

    @Test
    fun joinSmbPath_handlesParentAndChildSlashCombinations() {
        assertEquals("/share/a.txt", FilesNetworkGateway.joinSmbPath("/share/", "/a.txt"))
        assertEquals("/share/a.txt", FilesNetworkGateway.joinSmbPath("/share", "a.txt"))
    }

    @Test
    fun smbParentPath_handlesRootAndLeaf() {
        assertEquals("/share", FilesNetworkGateway.smbParentPath("/share/a.txt"))
        assertEquals("/", FilesNetworkGateway.smbParentPath("/a.txt"))
        assertEquals("/", FilesNetworkGateway.smbParentPath("/"))
    }

    @Test
    fun buildSmbFileUrl_preservesSpacesCjkAndPunctuationInJcifsUncPath() {
        val config = NetworkConfigEntity(
            name = "nas",
            protocol = NetworkProtocol.SMB,
            host = "192.168.1.5",
            port = 445,
            username = "user",
            password = "secret",
            defaultPath = "/"
        )
        val path = "/My Share/My Docs/测试 文件 (1) [2] & 100%.mhtml"

        val url = FilesNetworkGateway.buildSmbFileUrl(config, path)
        assertEquals("smb://192.168.1.5:445$path", url)

        val smbFile = SmbFile(url, FilesSmbGateway.smbContext(config))
        assertEquals("My Share", smbFile.share)
        assertEquals("\\My Docs\\测试 文件 (1) [2] & 100%.mhtml", smbFile.uncPath)
    }

    @Test
    fun buildSmbDirUrl_appendsTrailingSlashWithoutPercentEncoding() {
        val config = NetworkConfigEntity(
            name = "nas",
            protocol = NetworkProtocol.SMB,
            host = "nas.local",
            port = 445,
            username = "user",
            password = "",
            defaultPath = "/"
        )
        val url = FilesNetworkGateway.buildSmbDirUrl(config, "/共享 目录/子目录")
        assertEquals("smb://nas.local:445/共享 目录/子目录/", url)
    }

    @Test
    fun buildFtpUrl_rejectsControlCharsAndInvalidHostOrPort() {
        val base = NetworkConfigEntity(
            name = "ftp",
            protocol = NetworkProtocol.FTP,
            host = "ftp.example.test",
            port = 21,
            username = "alice",
            password = "secret",
            defaultPath = "/"
        )

        assertTrue(runCatching { FilesNetworkGateway.buildFtpUrl(base.copy(username = "a\r\nQUIT"), "/", "d", "UTF-8") }.isFailure)
        assertTrue(runCatching { FilesNetworkGateway.buildFtpUrl(base.copy(password = "p\nQUIT"), "/", "d", "UTF-8") }.isFailure)
        assertTrue(runCatching { FilesNetworkGateway.buildFtpUrl(base, "/dir\r\nRETR /x", "i", "UTF-8") }.isFailure)
        assertTrue(runCatching { FilesNetworkGateway.buildFtpUrl(base.copy(host = "bad/host"), "/", "d", "UTF-8") }.isFailure)
        assertTrue(runCatching { FilesNetworkGateway.buildFtpUrl(base.copy(port = 70000), "/", "d", "UTF-8") }.isFailure)
    }

    @Test
    fun buildFtpUrl_doesNotInjectAnonymousPasswordForNamedUser() {
        val namedEmptyPass = NetworkConfigEntity(
            name = "ftp",
            protocol = NetworkProtocol.FTP,
            host = "ftp.example.test",
            port = 21,
            username = "alice",
            password = "",
            defaultPath = "/"
        )
        val url = FilesNetworkGateway.buildFtpUrl(namedEmptyPass, "/docs", "d", "UTF-8")
        assertTrue(url.startsWith("ftp://alice:@ftp.example.test:21/"))
        assertFalse(url.contains("anonymous@"))
    }
}
