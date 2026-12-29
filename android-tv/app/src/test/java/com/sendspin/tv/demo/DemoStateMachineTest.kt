package com.sendspin.tv.demo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoStateMachineTest {

    // MARK: - Start

    @Test
    fun testStartFromInactiveStartsEngine() {
        val m = DemoStateMachine()
        assertEquals(DemoStateMachine.Effect.StartEngine, m.requestStart())
        assertTrue(m.isActive)
        assertEquals(DemoStateMachine.State.PLAYING, m.state)
    }

    @Test
    fun testStartIsIdempotent() {
        val m = DemoStateMachine()
        m.requestStart()
        assertNull("second start must not emit a duplicate effect", m.requestStart())
    }

    // THE core invariant: the server always wins — demo can't even start while a real
    // Sendspin stream is active.
    @Test
    fun testStartRefusedWhileServerStreamActive() {
        val m = DemoStateMachine()
        assertNull(m.serverStreamChanged(active = true))
        assertNull("demo must not start over a live server stream", m.requestStart())
        assertFalse(m.isActive)
    }

    @Test
    fun testStartAllowedAgainAfterServerStreamEnds() {
        val m = DemoStateMachine()
        m.serverStreamChanged(active = true)
        m.serverStreamChanged(active = false)
        assertEquals(DemoStateMachine.Effect.StartEngine, m.requestStart())
    }

    // MARK: - Server takeover

    @Test
    fun testServerStreamStartStopsPlayingDemo() {
        val m = DemoStateMachine()
        m.requestStart()
        assertEquals(
            DemoStateMachine.Effect.StopEngine(DemoStateMachine.ExitReason.SERVER_STREAM_STARTED),
            m.serverStreamChanged(active = true),
        )
        assertFalse(m.isActive)
    }

    @Test
    fun testServerStreamStartStopsPausedDemoToo() {
        val m = DemoStateMachine()
        m.requestStart()
        m.togglePause()
        assertEquals(DemoStateMachine.State.PAUSED, m.state)
        assertEquals(
            DemoStateMachine.Effect.StopEngine(DemoStateMachine.ExitReason.SERVER_STREAM_STARTED),
            m.serverStreamChanged(active = true),
        )
        assertFalse(m.isActive)
    }

    @Test
    fun testServerStreamEndNeverAutoRestartsDemo() {
        val m = DemoStateMachine()
        m.requestStart()
        m.serverStreamChanged(active = true) // demo killed
        assertNull("stream end must not restart the demo", m.serverStreamChanged(active = false))
        assertFalse(m.isActive)
    }

    @Test
    fun testServerStreamStartWhileInactiveEmitsNothing() {
        val m = DemoStateMachine()
        assertNull(m.serverStreamChanged(active = true))
        assertNull(m.serverStreamChanged(active = false))
    }

    // MARK: - Exit / pause / failure

    @Test
    fun testUserExitStopsEngine() {
        val m = DemoStateMachine()
        m.requestStart()
        assertEquals(
            DemoStateMachine.Effect.StopEngine(DemoStateMachine.ExitReason.USER_EXIT),
            m.requestExit(),
        )
        assertFalse(m.isActive)
    }

    @Test
    fun testExitWhileInactiveIsANoOp() {
        val m = DemoStateMachine()
        assertNull(m.requestExit())
    }

    @Test
    fun testTogglePauseCycles() {
        val m = DemoStateMachine()
        assertNull("pause before start must no-op", m.togglePause())
        m.requestStart()
        assertEquals(DemoStateMachine.Effect.PauseEngine, m.togglePause())
        assertEquals(DemoStateMachine.State.PAUSED, m.state)
        assertTrue("paused demo is still an active demo session", m.isActive)
        assertEquals(DemoStateMachine.Effect.ResumeEngine, m.togglePause())
        assertEquals(DemoStateMachine.State.PLAYING, m.state)
    }

    @Test
    fun testEngineFailureDropsToInactive() {
        val m = DemoStateMachine()
        m.requestStart()
        assertEquals(
            DemoStateMachine.Effect.StopEngine(DemoStateMachine.ExitReason.ENGINE_FAILURE),
            m.engineFailed(),
        )
        assertFalse(m.isActive)
        assertNull("failure while inactive must no-op", m.engineFailed())
    }

    @Test
    fun testRestartAfterExit() {
        val m = DemoStateMachine()
        m.requestStart()
        m.requestExit()
        assertEquals(
            "demo must be restartable after exit",
            DemoStateMachine.Effect.StartEngine,
            m.requestStart(),
        )
    }
}
