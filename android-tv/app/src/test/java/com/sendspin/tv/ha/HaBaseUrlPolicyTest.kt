package com.sendspin.tv.ha

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HaBaseUrlPolicyTest {

    @Test
    fun `accept reject table`() {
        val allowed = listOf(
            "http://192.168.1.10:8123",
            "http://10.0.0.5",
            "http://172.16.0.1:8123",
            "http://172.31.255.255",
            "http://127.0.0.1:8123",
            "http://homeassistant.local:8123",
            "http://ha.local",
            "homeassistant.local",
            "192.168.1.10:8123",
            "http://homeassistant.lan:8123",
            "https://ha.example.com",
            "https://example.com",
            "https://1.1.1.1",
            "https://homeassistant.local",
        )
        val rejected = listOf(
            "http://example.com",
            "http://ha.example.com:8123",
            "http://1.1.1.1",
            "http://8.8.8.8:8123",
            "http://172.32.0.1",
            "http://192.169.0.1",
            "http://11.0.0.1",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "data:text/html,hi",
            "ftp://192.168.1.1",
            "",
            "   ",
        )
        for (url in allowed) {
            assertTrue("expected allowed: $url", HaBaseUrlPolicy.isAllowed(url))
        }
        for (url in rejected) {
            assertFalse("expected rejected: $url", HaBaseUrlPolicy.isAllowed(url))
        }
    }
}
