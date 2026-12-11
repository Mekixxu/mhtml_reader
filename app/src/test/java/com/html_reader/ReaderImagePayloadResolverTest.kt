package com.html_reader

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReaderImagePayloadResolverTest {

    private val texts = ImageSaveErrorTexts(
        failed = "failed",
        unsupportedSource = "unsupported",
        invalidDataUrl = "invalid",
        emptyData = "empty",
        tooLarge = "too large"
    )

    @Test
    fun resolve_blocksHttpImagesWhenNetworkDisallowedForOfflineMhtml() {
        var opened = false
        val error = runCatching {
            ReaderImagePayloadResolver.resolve(
                source = "https://example.com/pic.png",
                allowNetwork = false,
                texts = texts,
                openConnection = {
                    opened = true
                    FakeHttpURLConnection(it, 200, "image/png", byteArrayOf(1, 2, 3))
                }
            )
        }.exceptionOrNull()

        assertFalse("must not open outbound HTTP connection for offline MHTML/HTML", opened)
        assertTrue(error is IllegalArgumentException)
        assertEquals("unsupported", error?.message)
    }

    @Test
    fun resolve_allowsDataUrlWhenNetworkDisallowedAndEnforcesMaxBytes() {
        val dataUrl = "data:image/png;base64,AQIDBA=="
        val payload = ReaderImagePayloadResolver.resolve(
            source = dataUrl,
            allowNetwork = false,
            texts = texts,
            maxBytes = 1024
        )

        assertEquals("image/png", payload.mimeType)
        assertTrue(payload.fileName.endsWith(".png"))
        assertTrue(byteArrayOf(1, 2, 3, 4).contentEquals(payload.bytes))

        val tooLargeError = runCatching {
            ReaderImagePayloadResolver.resolve(
                source = dataUrl,
                allowNetwork = false,
                texts = texts,
                maxBytes = 2
            )
        }.exceptionOrNull()
        assertEquals("too large", tooLargeError?.message)
    }

    @Test
    fun resolve_httpSuccess_returnsPayloadAndDisconnects() {
        val fake = FakeHttpURLConnection("https://example.com/photo.png", 200, "image/png", byteArrayOf(9, 8, 7))
        val payload = ReaderImagePayloadResolver.resolve(
            source = "https://example.com/photo.png",
            allowNetwork = true,
            texts = texts,
            openConnection = { fake }
        )

        assertTrue(fake.disconnected)
        assertEquals("image/png", payload.mimeType)
        assertEquals("photo.png", payload.fileName)
        assertTrue(byteArrayOf(9, 8, 7).contentEquals(payload.bytes))
    }

    @Test
    fun resolve_httpNon2xxOrNonImageMime_rejectsAndDisconnects() {
        val notFound = FakeHttpURLConnection("https://example.com/missing.png", 404, "image/png", byteArrayOf(1))
        val notFoundErr = runCatching {
            ReaderImagePayloadResolver.resolve("https://example.com/missing.png", true, texts, openConnection = { notFound })
        }.exceptionOrNull()
        assertTrue(notFound.disconnected)
        assertEquals("failed", notFoundErr?.message)

        val htmlPage = FakeHttpURLConnection("https://example.com/page", 200, "text/html; charset=utf-8", "<html>".toByteArray())
        val htmlErr = runCatching {
            ReaderImagePayloadResolver.resolve("https://example.com/page", true, texts, openConnection = { htmlPage })
        }.exceptionOrNull()
        assertTrue(htmlPage.disconnected)
        assertEquals("unsupported", htmlErr?.message)
    }

    private class FakeHttpURLConnection(
        url: String,
        private val status: Int,
        private val mime: String?,
        private val body: ByteArray
    ) : HttpURLConnection(URL(url)) {
        var disconnected = false

        override fun connect() = Unit
        override fun disconnect() {
            disconnected = true
        }
        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int = status
        override fun getContentType(): String? = mime
        override fun getContentLengthLong(): Long = body.size.toLong()
        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
    }
}
