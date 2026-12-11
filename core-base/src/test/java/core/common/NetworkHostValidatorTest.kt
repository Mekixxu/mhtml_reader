package core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkHostValidatorTest {

    @Test
    fun isValidHost_acceptsHostnamesIpv4AndIpv6() {
        assertTrue(NetworkHostValidator.isValidHost("nas.local"))
        assertTrue(NetworkHostValidator.isValidHost(" 192.168.1.10 "))
        assertTrue(NetworkHostValidator.isValidHost("2001:db8::1"))
        assertTrue(NetworkHostValidator.isValidHost("[2001:db8::1]"))
        assertTrue(NetworkHostValidator.isValidHost("my_nas-01"))
    }

    @Test
    fun isValidHost_rejectsBlankWhitespaceControlCharsDelimitersAndHostPort() {
        assertFalse(NetworkHostValidator.isValidHost(""))
        assertFalse(NetworkHostValidator.isValidHost("   "))
        assertFalse(NetworkHostValidator.isValidHost("bad host"))
        assertFalse(NetworkHostValidator.isValidHost("host\r\n"))
        assertFalse(NetworkHostValidator.isValidHost("ftp://host"))
        assertFalse(NetworkHostValidator.isValidHost("user@host"))
        assertFalse(NetworkHostValidator.isValidHost("host/path"))
        assertFalse(NetworkHostValidator.isValidHost("host?q=1"))
        assertFalse(NetworkHostValidator.isValidHost("host#frag"))
        assertFalse(NetworkHostValidator.isValidHost("example.com:21"))
        assertFalse(NetworkHostValidator.isValidHost("[not-ipv6]"))
    }

    @Test
    fun formatHostForUrl_bracketsRawIpv6AndTrimsValidHost() {
        assertEquals("nas.local", NetworkHostValidator.formatHostForUrl(" nas.local "))
        assertEquals("[2001:db8::1]", NetworkHostValidator.formatHostForUrl("2001:db8::1"))
        assertEquals("[2001:db8::1]", NetworkHostValidator.formatHostForUrl("[2001:db8::1]"))
    }

    @Test
    fun isValidPort_checksBounds() {
        assertTrue(NetworkHostValidator.isValidPort(1))
        assertTrue(NetworkHostValidator.isValidPort(21))
        assertTrue(NetworkHostValidator.isValidPort(445))
        assertTrue(NetworkHostValidator.isValidPort(65535))
        assertFalse(NetworkHostValidator.isValidPort(0))
        assertFalse(NetworkHostValidator.isValidPort(-1))
        assertFalse(NetworkHostValidator.isValidPort(65536))
    }

    @Test
    fun containsControlChars_detectsCrLfAndNull() {
        assertTrue(NetworkHostValidator.containsControlChars("a\rb"))
        assertTrue(NetworkHostValidator.containsControlChars("a\nb"))
        assertTrue(NetworkHostValidator.containsControlChars("a\u0000b"))
        assertFalse(NetworkHostValidator.containsControlChars("normal pass 123"))
    }
}
