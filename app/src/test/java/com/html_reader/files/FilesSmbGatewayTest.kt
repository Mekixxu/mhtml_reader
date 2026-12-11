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
}
