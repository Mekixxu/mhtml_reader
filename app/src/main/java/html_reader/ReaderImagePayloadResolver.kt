package com.html_reader

import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

internal data class ImagePayload(
    val bytes: ByteArray,
    val mimeType: String,
    val fileName: String
)

internal data class ImageSaveErrorTexts(
    val failed: String,
    val unsupportedSource: String,
    val invalidDataUrl: String,
    val emptyData: String,
    val tooLarge: String
)

internal object ReaderImagePayloadResolver {
    const val MAX_IMAGE_BYTES = 20 * 1024 * 1024

    fun resolve(
        source: String,
        allowNetwork: Boolean,
        texts: ImageSaveErrorTexts,
        maxBytes: Int = MAX_IMAGE_BYTES,
        openConnection: (String) -> HttpURLConnection = { URL(it).openConnection() as HttpURLConnection }
    ): ImagePayload {
        return when {
            source.startsWith("data:", ignoreCase = true) -> resolveDataUrlPayload(source, texts, maxBytes)
            isHttpUrl(source) -> {
                if (!allowNetwork) throw IllegalArgumentException(texts.unsupportedSource)
                resolveHttpPayload(source, texts, maxBytes, openConnection)
            }
            else -> throw IllegalArgumentException(texts.unsupportedSource)
        }
    }

    private fun isHttpUrl(source: String): Boolean =
        source.startsWith("http://", ignoreCase = true) || source.startsWith("https://", ignoreCase = true)

    private fun resolveHttpPayload(
        source: String,
        texts: ImageSaveErrorTexts,
        maxBytes: Int,
        openConnection: (String) -> HttpURLConnection
    ): ImagePayload {
        val connection = openConnection(source).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            doInput = true
        }
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException(texts.failed)
            }
            val mimeType = requireImageMimeType(connection.contentType, texts)
            if (connection.contentLengthLong > maxBytes) {
                throw IllegalStateException(texts.tooLarge)
            }
            val bytes = connection.inputStream.use { stream ->
                readWithSizeLimit(stream, maxBytes, texts.tooLarge)
            }
            if (bytes.isEmpty()) throw IllegalStateException(texts.emptyData)
            return ImagePayload(bytes = bytes, mimeType = mimeType, fileName = buildHttpFileName(source, mimeType))
        } finally {
            connection.disconnect()
        }
    }

    private fun resolveDataUrlPayload(
        source: String,
        texts: ImageSaveErrorTexts,
        maxBytes: Int
    ): ImagePayload {
        val commaIndex = source.indexOf(',')
        if (commaIndex <= 5) throw IllegalArgumentException(texts.invalidDataUrl)
        val metadata = source.substring(5, commaIndex)
        val payload = source.substring(commaIndex + 1)
        val mimeTypeToken = metadata.substringBefore(';').takeIf { it.contains('/') }
        val mimeType = normalizeDataMimeType(mimeTypeToken)
        val isBase64 = metadata.split(';').any { it.equals("base64", ignoreCase = true) }
        val bytes = decodeDataBytes(payload, isBase64, maxBytes, texts)
        if (bytes.isEmpty()) throw IllegalStateException(texts.emptyData)
        val extension = extensionFromMimeType(mimeType)
        return ImagePayload(bytes = bytes, mimeType = mimeType, fileName = "image_${System.currentTimeMillis()}.$extension")
    }

    private fun decodeDataBytes(
        payload: String,
        isBase64: Boolean,
        maxBytes: Int,
        texts: ImageSaveErrorTexts
    ): ByteArray {
        return if (isBase64) {
            if (payload.length.toLong() * 3 / 4 > maxBytes) throw IllegalStateException(texts.tooLarge)
            Base64.decode(payload, Base64.DEFAULT)
        } else {
            val decoded = Uri.decode(payload)
            if (decoded.length > maxBytes) throw IllegalStateException(texts.tooLarge)
            decoded.toByteArray(Charsets.UTF_8)
        }
    }

    private fun readWithSizeLimit(stream: InputStream, maxBytes: Int, tooLargeMessage: String): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxBytes) throw IllegalStateException(tooLargeMessage)
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun requireImageMimeType(contentType: String?, texts: ImageSaveErrorTexts): String {
        val normalized = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (!normalized.startsWith("image/")) throw IllegalStateException(texts.unsupportedSource)
        return normalized
    }

    private fun normalizeDataMimeType(contentType: String?): String {
        val normalized = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return if (normalized.startsWith("image/")) normalized else "image/jpeg"
    }

    private fun buildHttpFileName(source: String, mimeType: String): String {
        val suggested = Uri.parse(source).lastPathSegment
            ?.substringBefore('?')
            ?.substringBefore('#')
            ?.ifBlank { null }
        val extension = extensionFromMimeType(mimeType)
        val baseName = sanitizeFileName(suggested ?: "image_${System.currentTimeMillis()}")
        return if (baseName.contains('.')) baseName else "$baseName.$extension"
    }

    private fun sanitizeFileName(value: String): String {
        val cleaned = value.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return cleaned.ifBlank { "image_${System.currentTimeMillis()}" }
    }

    private fun extensionFromMimeType(mimeType: String): String = when (mimeType.lowercase(Locale.ROOT)) {
        "image/png" -> "png"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/bmp" -> "bmp"
        "image/svg+xml" -> "svg"
        else -> "jpg"
    }
}
