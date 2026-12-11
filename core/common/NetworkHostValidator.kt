package core.common

/**
 * Shared validation for SMB/FTP host, port, and control characters across UI,
 * domain validators, and URL builders.
 */
object NetworkHostValidator {
    private val IPV6_CHARS = Regex("^[0-9a-fA-F:.]+$")

    fun isValidHost(raw: String): Boolean {
        if (containsControlChars(raw)) return false
        val host = raw.trim()
        if (host.isEmpty()) return false
        if (host.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return false
        if (host.any { it == '/' || it == '\\' || it == '@' || it == '?' || it == '#' }) return false
        if (host.startsWith('[') || host.endsWith(']')) {
            if (!host.startsWith('[') || !host.endsWith(']') || host.length <= 2) return false
            val inner = host.substring(1, host.length - 1)
            return inner.contains(':') && IPV6_CHARS.matches(inner)
        }
        if (host.contains(':')) {
            return host.count { it == ':' } >= 2 && IPV6_CHARS.matches(host)
        }
        return true
    }

    fun formatHostForUrl(raw: String): String {
        val host = raw.trim()
        require(isValidHost(host)) { "Invalid network host" }
        return if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
    }

    fun isValidPort(port: Int): Boolean = port in 1..65535

    fun containsControlChars(value: String): Boolean =
        value.any { it == '\r' || it == '\n' || it == '\u0000' }
}
