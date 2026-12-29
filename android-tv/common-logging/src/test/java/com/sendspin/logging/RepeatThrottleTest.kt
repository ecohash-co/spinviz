package com.sendspin.logging

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepeatThrottleTest {

    @Test fun `allows up to N calls per window then suppresses`() {
        val t = RepeatThrottle(windowMs = 60_000L, allowedPerWindow = 3)
        assertFalse(t.shouldSuppress("tag", "msg"))
        assertFalse(t.shouldSuppress("tag", "msg"))
        assertFalse(t.shouldSuppress("tag", "msg"))
        // 4th inside the window is suppressed.
        assertTrue(t.shouldSuppress("tag", "msg"))
        assertTrue(t.shouldSuppress("tag", "msg"))
    }

    @Test fun `different tags are tracked independently`() {
        val t = RepeatThrottle(windowMs = 60_000L, allowedPerWindow = 1)
        assertFalse(t.shouldSuppress("A", "msg"))
        assertTrue(t.shouldSuppress("A", "msg"))
        // Different tag => its own window.
        assertFalse(t.shouldSuppress("B", "msg"))
    }

    @Test fun `message prefix collapses variants`() {
        val t = RepeatThrottle(windowMs = 60_000L, allowedPerWindow = 1)
        // The throttle keys on tag + first 80 chars; two messages sharing the
        // first 80 chars are the same key. The prefix below is 85 chars so
        // everything past it is invisible to the throttle.
        val prefix = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA x="
        check(prefix.length >= 80) { "prefix must be >= 80 chars (actual=${prefix.length})" }
        assertFalse(t.shouldSuppress("audio", prefix + "1822"))
        assertTrue(t.shouldSuppress("audio", prefix + "1823"))
    }
}
