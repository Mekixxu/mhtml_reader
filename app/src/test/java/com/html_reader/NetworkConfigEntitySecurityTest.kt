package com.html_reader

import core.database.entity.NetworkConfigEntity
import core.database.entity.enums.NetworkProtocol
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkConfigEntitySecurityTest {

    @Test
    fun toString_redactsNonEmptyPasswordAndKeepsNonSecretFields() {
        val entity = NetworkConfigEntity(
            id = 42L,
            name = "HomeNAS",
            protocol = NetworkProtocol.SMB,
            host = "192.168.1.10",
            port = 445,
            username = "alice",
            password = "SuperSecretPassword!@#",
            defaultPath = "/docs",
            encoding = "UTF-8"
        )

        val text = entity.toString()

        assertFalse("plaintext password must never appear in toString()", text.contains("SuperSecretPassword!@#"))
        assertTrue(text.contains("password=***"))
        assertTrue(text.contains("name=HomeNAS"))
        assertTrue(text.contains("host=192.168.1.10"))
    }
}
