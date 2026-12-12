package com.html_reader.files

import core.database.entity.NetworkConfigEntity
import core.database.entity.enums.NetworkProtocol
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

class FilesSmbGatewayTest {

    private val config = NetworkConfigEntity(
        name = "nas",
        protocol = NetworkProtocol.SMB,
        host = "192.168.1.5",
        port = 445,
        username = "user",
        password = "secret",
        defaultPath = "/"
    )

    @Test
    fun renameEntry_rejectsShareRootAndServerRoot() = runBlocking {
        val shareRoot = BrowserEntry(
            localFile = null,
            ftpPath = null,
            smbPath = "/ShareName",
            name = "ShareName",
            isDirectory = true,
            sizeBytes = 0L,
            modifiedEpochMs = null,
            modifiedText = null
        )
        val serverRoot = shareRoot.copy(smbPath = "/", name = "/")

        val shareError = runCatching { FilesSmbGateway.renameEntry(config, shareRoot, "Other") }.exceptionOrNull()
        val rootError = runCatching { FilesSmbGateway.renameEntry(config, serverRoot, "Other") }.exceptionOrNull()

        assertTrue(shareError is FilesTransferException.PermissionDenied)
        assertTrue(rootError is FilesTransferException.PermissionDenied)
    }

    @Test
    fun deleteEntry_rejectsShareRootAndServerRoot() = runBlocking {
        val shareRoot = BrowserEntry(
            localFile = null,
            ftpPath = null,
            smbPath = "/ShareName",
            name = "ShareName",
            isDirectory = true,
            sizeBytes = 0L,
            modifiedEpochMs = null,
            modifiedText = null
        )
        val serverRoot = shareRoot.copy(smbPath = "/", name = "/")

        val shareError = runCatching { FilesSmbGateway.deleteEntry(config, shareRoot) }.exceptionOrNull()
        val rootError = runCatching { FilesSmbGateway.deleteEntry(config, serverRoot) }.exceptionOrNull()

        assertTrue(shareError is FilesTransferException.PermissionDenied)
        assertTrue(rootError is FilesTransferException.PermissionDenied)
    }

    @Test
    fun smbPasswordAuth_initializesMd4AndGeneratesNtlmType1AndV2Response() {
        val md4 = jcifs.util.Crypto.getMD4()
        val digest = md4.digest("secret".toByteArray(Charsets.UTF_16LE))
        assertTrue("MD4 digest must be 16 bytes", digest.size == 16)

        val ctx = FilesSmbGateway.smbContext(config)
        val auth = ctx.credentials as jcifs.smb.NtlmPasswordAuthenticator
        val ntlmContext = jcifs.smb.NtlmContext(ctx, auth, false)
        val type1Token = ntlmContext.initSecContext(ByteArray(0), 0, 0)
        assertTrue("NTLM Type 1 negotiate token must be non-empty", type1Token.isNotEmpty())

        val responseKeyNT = jcifs.smb.NtlmUtil.nTOWFv2("", "user", "secret")
        val ntlmV2 = jcifs.smb.NtlmUtil.getNTLMv2Response(
            responseKeyNT,
            ByteArray(8) { 0x11 },
            ByteArray(8) { 0x22 },
            System.currentTimeMillis(),
            ByteArray(0)
        )
        assertTrue("NTLMv2 response must be non-empty", ntlmV2.isNotEmpty())
    }
}
