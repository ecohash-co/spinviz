package com.sendspin.tv.ha

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HaPairingSessionTest {

    @Test
    fun `accept succeeds once with matching code`() {
        val s = HaPairingSession(code = "123456", port = 8080, createdAtMs = 1_000L, ttlMs = 60_000L)
        val ok = s.accept("123456", nowMs = 2_000L)
        assertTrue(ok is PairingAttempt.Accepted)
        assertTrue(ok.session.used)
        // Second accept on used session fails
        val again = ok.session.accept("123456", nowMs = 3_000L)
        assertTrue(again is PairingAttempt.Rejected)
        assertTrue(again.session.used)
    }

    @Test
    fun `wrong code rejected`() {
        val s = HaPairingSession(code = "123456", port = 8080, createdAtMs = 1_000L)
        val rejected = s.accept("000000", nowMs = 2_000L)
        assertTrue(rejected is PairingAttempt.Rejected)
        assertEquals(1, rejected.session.failedAttempts)
        assertTrue(rejected.session.isAcceptable(nowMs = 2_000L))
    }

    @Test
    fun `expired session rejected`() {
        val s = HaPairingSession(code = "123456", port = 8080, createdAtMs = 1_000L, ttlMs = 1_000L)
        assertTrue(s.isExpired(nowMs = 2_500L))
        val rejected = s.accept("123456", nowMs = 2_500L)
        assertTrue(rejected is PairingAttempt.Rejected)
        assertEquals(0, rejected.session.failedAttempts)
    }

    @Test
    fun `lockout after max failed code attempts`() {
        var s = HaPairingSession(
            code = "123456",
            port = 8080,
            createdAtMs = 1_000L,
            maxFailedAttempts = HaPairingSession.DEFAULT_MAX_FAILED_ATTEMPTS,
        )
        repeat(HaPairingSession.DEFAULT_MAX_FAILED_ATTEMPTS - 1) { n ->
            val r = s.accept("000000", nowMs = 2_000L)
            assertTrue("attempt ${n + 1} should reject", r is PairingAttempt.Rejected)
            s = r.session
            assertTrue(s.isAcceptable(nowMs = 2_000L))
            assertFalse(s.isLockedOut)
        }
        val last = s.accept("000000", nowMs = 2_000L)
        assertTrue(last is PairingAttempt.LockedOut)
        assertTrue(last.session.isLockedOut)
        assertFalse(last.session.isAcceptable(nowMs = 2_000L))
        // Correct code after lockout still fails and stays locked
        val after = last.session.accept("123456", nowMs = 3_000L)
        assertTrue(after is PairingAttempt.LockedOut)
        assertFalse(after.session.used)
    }

    @Test
    fun `correct code still accepted after four failures`() {
        var s = HaPairingSession(code = "123456", port = 1, createdAtMs = 1_000L, maxFailedAttempts = 5)
        repeat(4) { s = s.accept("000000", nowMs = 2_000L).session }
        val ok = s.accept("123456", nowMs = 2_000L)
        assertTrue(ok is PairingAttempt.Accepted)
        assertTrue(ok.session.used)
        assertFalse(ok.session.isLockedOut)
    }

    @Test
    fun `pairUrl includes host port and code`() {
        val url = HaPairingSession.pairUrl("192.168.1.20", 4711, "654321")
        assertEquals("http://192.168.1.20:4711/pair?code=654321", url)
    }

    @Test
    fun `generateCode is zero-padded digits`() {
        val code = HaPairingSession.generateCode(6)
        assertEquals(6, code.length)
        assertTrue(code.all { it.isDigit() })
    }

    @Test
    fun `remainingSeconds floors at zero`() {
        val s = HaPairingSession(code = "1", port = 1, createdAtMs = 0L, ttlMs = 5_000L)
        assertEquals(0L, s.remainingSeconds(nowMs = 10_000L))
        assertEquals(3L, s.remainingSeconds(nowMs = 2_000L))
    }
}
