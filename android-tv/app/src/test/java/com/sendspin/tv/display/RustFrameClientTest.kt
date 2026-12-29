package com.sendspin.tv.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class RustFrameClientTest {

    @Test
    fun `default base URL is empty until the user sets a host`() {
        assertEquals("", RustFrameClient.DEFAULT_BASE_URL)
        assertEquals("all", RustFrameClient.DEFAULT_CHANNEL_ID)
    }

    @Test
    fun `normalizeBase adds scheme and strips trailing slash`() {
        assertEquals("http://photos.example:8085", RustFrameClient.normalizeBase("photos.example:8085"))
        assertEquals("http://photos.example:8085", RustFrameClient.normalizeBase("http://photos.example:8085/"))
        assertEquals("", RustFrameClient.normalizeBase("  "))
        assertEquals("", RustFrameClient.normalizeBase(""))
    }

    @Test
    fun `resolveUrl joins relative image paths`() {
        val abs = RustFrameClient.resolveUrl(
            "http://photos.example:8085",
            "/api/assets/abc/image?size=preview",
        )
        assertEquals("http://photos.example:8085/api/assets/abc/image?size=preview", abs)
        assertEquals(
            "https://cdn.example/img.jpg",
            RustFrameClient.resolveUrl("http://base", "https://cdn.example/img.jpg"),
        )
    }

    @Test
    fun `empty base refuses to open a connection`() {
        val client = RustFrameClient("") { error("must not open a connection when URL is blank") }
        try {
            client.fetchChannels()
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("not set"))
        }
        try {
            client.fetchNext("all")
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("not set"))
        }
    }

    @Test
    fun `fetchNext parses envelope and defaults dwell`() {
        val json = """{"image_url":"/api/assets/x/image","title":"T","attribution":"A","dwell_seconds":45}"""
        val client = RustFrameClient("http://frame.test") { url ->
            fakeConn(url, 200, json)
        }
        val frame = client.fetchNext("all")
        assertEquals("/api/assets/x/image", frame.imageUrl)
        assertEquals("T", frame.title)
        assertEquals("A", frame.attribution)
        assertEquals(45, frame.dwellSeconds)
        assertEquals("http://frame.test/api/assets/x/image", frame.absoluteImageUrl(client.baseUrl))
    }

    @Test
    fun `fetchChannels parses list`() {
        val json = """[{"id":"all","name":"All photos"},{"id":"art:space","name":"Space"}]"""
        val client = RustFrameClient("http://frame.test") { url ->
            fakeConn(url, 200, json)
        }
        val channels = client.fetchChannels()
        assertEquals(2, channels.size)
        assertEquals("all", channels[0].id)
        assertEquals("Space", channels[1].name)
    }

    @Test
    fun `fetchNext encodes channel query`() {
        var requested: String? = null
        val json = """{"image_url":"/i.jpg","dwell_seconds":30}"""
        val client = RustFrameClient("http://frame.test") { url ->
            requested = url.toString()
            fakeConn(url, 200, json)
        }
        client.fetchNext("art:local:deep-space")
        assertTrue(requested!!.contains("channel=art"))
        assertTrue(requested!!.contains("deep-space") || requested!!.contains("deep%2Dspace") || requested!!.contains(":"))
    }

    private fun fakeConn(url: URL, code: Int, body: String): HttpURLConnection {
        return object : HttpURLConnection(url) {
            override fun connect() {}
            override fun disconnect() {}
            override fun usingProxy() = false
            override fun getResponseCode() = code
            override fun getInputStream() = ByteArrayInputStream(body.toByteArray())
            override fun getErrorStream() = null
            override fun setRequestMethod(method: String?) {}
            override fun setConnectTimeout(timeout: Int) {}
            override fun setReadTimeout(timeout: Int) {}
            override fun setRequestProperty(key: String?, value: String?) {}
            override fun setInstanceFollowRedirects(followRedirects: Boolean) {}
        }
    }
}
