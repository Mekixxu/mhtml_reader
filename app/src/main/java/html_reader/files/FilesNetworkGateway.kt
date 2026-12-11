package com.html_reader.files

import core.common.NetworkHostValidator
import core.database.entity.NetworkConfigEntity
import java.io.File
import java.net.URLEncoder
import java.net.URL
import java.security.MessageDigest

object FilesNetworkGateway {
    fun normalizeFtpPath(path: String): String {
        val trimmed = path.trim()
        if (trimmed.isBlank()) return "/"
        val normalized = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        return normalized.replace(Regex("/+"), "/")
    }

    fun joinFtpPath(parent: String, child: String): String {
        val p = normalizeFtpPath(parent).trimEnd('/')
        val c = child.trimStart('/')
        return normalizeFtpPath("$p/$c")
    }

    fun ftpParentPath(path: String): String {
        val normalized = normalizeFtpPath(path).trimEnd('/')
        if (normalized.isBlank() || normalized == "/") return "/"
        val idx = normalized.lastIndexOf('/')
        return if (idx <= 0) "/" else normalized.substring(0, idx)
    }

    fun normalizeSmbPath(path: String): String {
        val trimmed = path.trim()
        if (trimmed.isBlank()) return "/"
        val normalized = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        return normalized.replace(Regex("/+"), "/")
    }

    fun joinSmbPath(parent: String, child: String): String {
        val p = normalizeSmbPath(parent).trimEnd('/')
        val c = child.trimStart('/')
        return normalizeSmbPath("$p/$c")
    }

    fun smbParentPath(path: String): String {
        val normalized = normalizeSmbPath(path).trimEnd('/')
        if (normalized.isBlank() || normalized == "/") return "/"
        val idx = normalized.lastIndexOf('/')
        return if (idx <= 0) "/" else normalized.substring(0, idx)
    }

    /**
     * 构建 FTP URL。java.net.URL 的 FTP 协议不支持显式凭据传入，
     * 当前实现必须把用户名/密码编码进 URL。
     * 安全边界：调用方禁止打印或持久化该 URL；密码只从已解密的
     * NetworkConfigRepository 实体中读取。
     */
    fun buildFtpUrl(config: NetworkConfigEntity, path: String, type: String, charset: String): String {
        require(!NetworkHostValidator.containsControlChars(config.username)) { "Invalid FTP username" }
        require(!NetworkHostValidator.containsControlChars(config.password)) { "Invalid FTP credential" }
        require(!NetworkHostValidator.containsControlChars(path)) { "Invalid FTP path" }
        require(NetworkHostValidator.isValidPort(config.port)) { "Invalid FTP port" }
        val formattedHost = NetworkHostValidator.formatHostForUrl(config.host)
        val user = config.username.trim().ifBlank { "anonymous" }
        val pass = if (config.password.isBlank() && user.equals("anonymous", ignoreCase = true)) {
            "anonymous@"
        } else {
            config.password
        }
        val encodedUser = encodeSegment(user, charset)
        val encodedPass = encodeSegment(pass, charset)
        val normalized = normalizeFtpPath(path)
        val encodedPath = normalized
            .split("/")
            .joinToString("/") { segment -> if (segment.isBlank()) "" else encodeSegment(segment, charset) }
        val finalPath = if (type == "d" && !encodedPath.endsWith("/")) "$encodedPath/" else encodedPath
        return "ftp://$encodedUser:$encodedPass@$formattedHost:${config.port}$finalPath;type=$type"
    }

    fun buildSmbDirUrl(config: NetworkConfigEntity, path: String): String {
        val url = buildSmbFileUrl(config, path)
        return if (url.endsWith("/")) url else "$url/"
    }

    fun buildSmbFileUrl(config: NetworkConfigEntity, path: String): String {
        require(NetworkHostValidator.isValidPort(config.port)) { "Invalid SMB port" }
        require(!NetworkHostValidator.containsControlChars(path) && !path.contains('?')) { "Invalid SMB path" }
        val formattedHost = NetworkHostValidator.formatHostForUrl(config.host)
        // jcifs-ng passes URL paths verbatim into UNC paths without percent-decoding;
        // keep UTF-8 segments, spaces, and punctuation unencoded.
        val normalized = normalizeSmbPath(path)
        return "smb://$formattedHost:${config.port}$normalized"
    }

    fun encodeSegment(value: String, charset: String): String {
        return runCatching { URLEncoder.encode(value, charset) }
            .getOrDefault(URLEncoder.encode(value, "UTF-8"))
            .replace("+", "%20")
    }

    fun createUniqueCacheFile(baseDir: File, displayName: String, uniquenessKey: String): File {
        if (!baseDir.exists()) baseDir.mkdirs()
        val safeName = displayName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val suffix = hashHex(uniquenessKey).take(10)
        val dotted = safeName.lastIndexOf('.')
        val fileName = if (dotted in 1 until safeName.lastIndex) {
            safeName.substring(0, dotted) + "_$suffix" + safeName.substring(dotted)
        } else {
            "${safeName}_$suffix"
        }
        return File(baseDir, fileName)
    }

    fun openFtpStream(config: NetworkConfigEntity, path: String, charset: String) =
        URL(buildFtpUrl(config, path, "i", charset)).openStream()

    private fun hashHex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
