package co.ecohash.sendspin.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * I-5 underrun → client/state{error} state machine (spec §1.5). Union of the
 * two donor suites (Wave 4):
 *  - the companion app `SendspinWave2Test` underrun_* tests — default construction
 *    (disarmed until [UnderrunStateMachine.onPlaybackStarted]).
 *  - Android TV `ClientSyncStateMachineTest` — `armedOnReset = true`
 *    construction (its AudioPlayer only signals underrun during active
 *    playout, so the machine is always armed).
 */
class UnderrunStateMachineTest {

    private val SYNC = ClientSyncState.SYNCHRONIZED
    private val ERROR = ClientSyncState.ERROR

    // ---- wire vocabulary (server-validated closed enum — I-3-class risk) ----

    @Test fun `client sync state wire values are the aiosendspin vocabulary`() {
        assertEquals("synchronized", ClientSyncState.SYNCHRONIZED.wire)
        assertEquals("buffering", ClientSyncState.BUFFERING.wire)
        assertEquals("error", ClientSyncState.ERROR.wire)
        // Closed vocabulary: exactly these three, nothing else ever on the wire.
        assertEquals(3, ClientSyncState.entries.size)
    }

    // ---- the companion app semantics: explicit arming via onPlaybackStarted ----

    @Test fun `startup buffering is not an underrun`() {
        val m = UnderrunStateMachine()
        // Not armed yet (no playout) — a starve before the first chunk plays must be a no-op.
        assertNull("starve before playout must not transition", m.onStarved())
        assertEquals(SYNC, m.state)
    }

    @Test fun `enter and recover emit one transition each`() {
        val m = UnderrunStateMachine()
        m.onPlaybackStarted()                       // playout began, detection armed
        assertEquals(ERROR, m.onStarved())
        assertEquals(ERROR, m.state)
        assertEquals(SYNC, m.onRecovered())
        assertEquals(SYNC, m.state)
    }

    @Test fun `dedups while starved and while healthy`() {
        val m = UnderrunStateMachine()
        m.onPlaybackStarted()
        assertEquals(ERROR, m.onStarved())
        // Repeated starves while already underrun must not re-emit (no client/state flap).
        assertNull(m.onStarved())
        assertNull(m.onStarved())
        assertEquals(SYNC, m.onRecovered())
        // A recovery while already healthy (ordinary first start) is a no-op.
        assertNull(m.onRecovered())
    }

    @Test fun `ordinary first start does not report recovery`() {
        // The player calls onRecovered() at every (re)start; an initial start (never
        // underrun) must not emit a spurious synchronized report.
        val m = UnderrunStateMachine()
        m.onPlaybackStarted()
        assertNull("first start is not a recovery", m.onRecovered())
    }

    @Test fun `reset disarms and clears`() {
        val m = UnderrunStateMachine()
        m.onPlaybackStarted()
        m.onStarved()
        m.reset()
        assertEquals(SYNC, m.state)
        // After reset (new stream) a starve before re-arming is again a no-op.
        assertNull(m.onStarved())
    }

    // ---- Android TV semantics: armedOnReset = true (always armed) ----

    @Test fun `armed machine starts synchronized`() {
        val m = UnderrunStateMachine(armedOnReset = true)
        assertEquals(SYNC, m.state)
        assertFalse(m.isError)
    }

    @Test fun `armed machine underrun transitions to error and emits error once`() {
        val m = UnderrunStateMachine(armedOnReset = true)
        assertEquals(ERROR, m.onStarved())   // first underrun emits error
        assertEquals(ERROR, m.state)
        assertTrue(m.isError)
    }

    @Test fun `armed machine repeated underruns while in error are idempotent`() {
        val m = UnderrunStateMachine(armedOnReset = true)
        m.onStarved()
        // A flapping buffer must NOT spam repeated error client/states.
        assertNull(m.onStarved())
        assertNull(m.onStarved())
        assertEquals(ERROR, m.state)
    }

    @Test fun `armed machine recovery in error emits synchronized`() {
        val m = UnderrunStateMachine(armedOnReset = true)
        m.onStarved()
        assertEquals(SYNC, m.onRecovered())  // hysteresis elapsed → resync
        assertEquals(SYNC, m.state)
        assertFalse(m.isError)
    }

    @Test fun `armed machine recovery when already synchronized is a no-op`() {
        val m = UnderrunStateMachine(armedOnReset = true)
        // No underrun happened — a spurious recovery must not emit.
        assertNull(m.onRecovered())
        assertEquals(SYNC, m.state)
    }

    @Test fun `armed machine full cycle error then recovery then error again`() {
        val m = UnderrunStateMachine(armedOnReset = true)
        assertEquals(ERROR, m.onStarved())
        assertEquals(SYNC, m.onRecovered())
        // A new underrun after recovery emits error again (fresh cycle).
        assertEquals(ERROR, m.onStarved())
        assertEquals(ERROR, m.state)
    }

    @Test fun `armed machine reset returns to synchronized and stays armed`() {
        val m = UnderrunStateMachine(armedOnReset = true)
        m.onStarved()
        m.reset()
        assertEquals(SYNC, m.state)
        // Reset restores construction-time arming: the next underrun emits error
        // again WITHOUT an onPlaybackStarted (Android TV's per-connection reset).
        assertEquals(ERROR, m.onStarved())
    }
}
