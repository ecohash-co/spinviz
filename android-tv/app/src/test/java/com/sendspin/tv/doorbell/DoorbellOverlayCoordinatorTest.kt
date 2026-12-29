package com.sendspin.tv.doorbell

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DoorbellOverlayCoordinatorTest {

    private val ding = DoorbellEvent(
        entityId = "binary_sensor.front_door_ding",
        newState = "on",
    )

    @Test
    fun `idle event ducks and announces then shows then dismisses`() = runTest {
        val ducks = mutableListOf<Float>()
        var unduckCount = 0

        val c = DoorbellOverlayCoordinator(
            scope = this,
            duck = { ducks.add(it) },
            unduck = { unduckCount++ },
            duckFactor = { 0.25f },
            showDurationMs = { 2_000L },
            announceMs = 250L,
            dismissMs = 300L,
        )

        c.onDoorbellEvent(ding, title = "Someone at the door", cameraEntity = "camera.front_door")
        runCurrent()

        assertEquals(DoorbellOverlayCoordinator.Phase.Announcing, c.phase)
        assertTrue(c.isVisible)
        assertEquals(listOf(0.25f), ducks)
        assertEquals("Someone at the door", c.state.value.title)
        assertEquals("camera.front_door", c.state.value.cameraEntity)

        advanceTimeBy(250)
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Showing, c.phase)

        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Dismissing, c.phase)
        assertEquals(1, unduckCount)

        advanceTimeBy(300)
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Idle, c.phase)
        assertFalse(c.isVisible)
    }

    @Test
    fun `back dismisses early and unducks`() = runTest {
        var unduckCount = 0
        val c = DoorbellOverlayCoordinator(
            scope = this,
            duck = {},
            unduck = { unduckCount++ },
            duckFactor = { 0.25f },
            showDurationMs = { 15_000L },
            announceMs = 250L,
            dismissMs = 300L,
        )

        c.onDoorbellEvent(ding, "Door", "camera.front_door")
        advanceTimeBy(250)
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Showing, c.phase)

        c.dismiss()
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Dismissing, c.phase)
        assertEquals(1, unduckCount)

        advanceTimeBy(300)
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Idle, c.phase)
    }

    @Test
    fun `coalesce while showing resets timer without double duck`() = runTest {
        val ducks = mutableListOf<Float>()
        var unduckCount = 0
        val c = DoorbellOverlayCoordinator(
            scope = this,
            duck = { ducks.add(it) },
            unduck = { unduckCount++ },
            duckFactor = { 0.25f },
            showDurationMs = { 5_000L },
            announceMs = 250L,
            dismissMs = 300L,
        )

        c.onDoorbellEvent(ding, "Door", "camera.front_door")
        advanceTimeBy(250)
        runCurrent()
        assertEquals(1, ducks.size)

        // Second ding mid-show.
        advanceTimeBy(1_000)
        runCurrent()
        c.onDoorbellEvent(ding.copy(entityId = "binary_sensor.side_door"), "Door", "camera.front_door")
        runCurrent()
        assertEquals(1, ducks.size) // no second duck
        assertEquals(DoorbellOverlayCoordinator.Phase.Showing, c.phase)

        // Original remaining time was 4s; coalesce restarts full 5s.
        advanceTimeBy(4_500)
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Showing, c.phase)

        advanceTimeBy(500)
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Dismissing, c.phase)
        assertEquals(1, unduckCount)
    }

    @Test
    fun `dismiss while idle is no-op`() = runTest {
        var unduckCount = 0
        val c = DoorbellOverlayCoordinator(
            scope = this,
            duck = {},
            unduck = { unduckCount++ },
            duckFactor = { 0.25f },
            showDurationMs = { 1_000L },
        )
        c.dismiss()
        runCurrent()
        assertEquals(0, unduckCount)
        assertEquals(DoorbellOverlayCoordinator.Phase.Idle, c.phase)
    }

    @Test
    fun `event during dismissing starts a new show and ducks again`() = runTest {
        val ducks = mutableListOf<Float>()
        var unduckCount = 0
        val c = coordinator(ducks, { unduckCount++ }, showMs = 1_000L)

        c.onDoorbellEvent(ding, "Door", "camera.front")
        advanceTimeBy(250)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Dismissing, c.phase)
        assertEquals(1, unduckCount)

        c.onDoorbellEvent(ding.copy(entityId = "binary_sensor.side"), "Door 2", "camera.side")
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Announcing, c.phase)
        assertEquals(2, ducks.size)
        assertEquals("Door 2", c.state.value.title)
        assertEquals("camera.side", c.state.value.cameraEntity)
        assertTrue(c.isVisible)
    }

    @Test
    fun `reset while showing unducks and hides`() = runTest {
        val ducks = mutableListOf<Float>()
        var unduckCount = 0
        val c = coordinator(ducks, { unduckCount++ }, showMs = 15_000L)
        c.onDoorbellEvent(ding, "Door", "camera.front")
        advanceTimeBy(250)
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Showing, c.phase)

        c.reset()
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Idle, c.phase)
        assertFalse(c.isVisible)
        assertEquals(1, unduckCount)
    }

    @Test
    fun `reset during dismissing does not double unduck`() = runTest {
        var unduckCount = 0
        val c = coordinator(mutableListOf(), { unduckCount++ }, showMs = 1_000L)
        c.onDoorbellEvent(ding, "Door", "camera.front")
        advanceTimeBy(250)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Dismissing, c.phase)
        assertEquals(1, unduckCount)

        c.reset()
        runCurrent()
        assertEquals(1, unduckCount)
        assertEquals(DoorbellOverlayCoordinator.Phase.Idle, c.phase)
    }

    @Test
    fun `reset while idle does not unduck`() = runTest {
        var unduckCount = 0
        val c = coordinator(mutableListOf(), { unduckCount++ })
        c.reset()
        assertEquals(0, unduckCount)
    }

    @Test
    fun `back during announcing unducks`() = runTest {
        var unduckCount = 0
        val c = coordinator(mutableListOf(), { unduckCount++ }, showMs = 15_000L)
        c.onDoorbellEvent(ding, "Door", "camera.front")
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Announcing, c.phase)
        c.dismiss()
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Dismissing, c.phase)
        assertEquals(1, unduckCount)
    }

    @Test
    fun `coalesce during announce does not double duck and still auto-dismisses`() = runTest {
        val ducks = mutableListOf<Float>()
        var unduckCount = 0
        val c = coordinator(ducks, { unduckCount++ }, showMs = 1_000L)
        c.onDoorbellEvent(ding, "Door", "camera.front")
        advanceTimeBy(100)
        runCurrent()
        c.onDoorbellEvent(ding.copy(entityId = "binary_sensor.side"), "Door", "camera.front")
        runCurrent()
        assertEquals(1, ducks.size)
        assertEquals(DoorbellOverlayCoordinator.Phase.Announcing, c.phase)

        advanceTimeBy(250)
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Showing, c.phase)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Dismissing, c.phase)
        assertEquals(1, unduckCount)
    }

    @Test
    fun `auto-dismiss timer cancelled when coalesced at the last millisecond`() = runTest {
        val ducks = mutableListOf<Float>()
        var unduckCount = 0
        val c = coordinator(ducks, { unduckCount++ }, showMs = 1_000L)
        c.onDoorbellEvent(ding, "Door", "camera.front")
        advanceTimeBy(250)
        runCurrent()
        // 1ms before the show timer fires, coalesce — old timer must not dismiss.
        advanceTimeBy(999)
        runCurrent()
        c.onDoorbellEvent(ding.copy(entityId = "binary_sensor.side"), "Door", "camera.front")
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Showing, c.phase)
        assertEquals(0, unduckCount)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Showing, c.phase)

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(DoorbellOverlayCoordinator.Phase.Dismissing, c.phase)
        assertEquals(1, unduckCount)
    }

    private fun kotlinx.coroutines.test.TestScope.coordinator(
        ducks: MutableList<Float>,
        onUnduck: () -> Unit,
        showMs: Long = 2_000L,
    ) = DoorbellOverlayCoordinator(
        scope = this,
        duck = { ducks.add(it) },
        unduck = onUnduck,
        duckFactor = { 0.25f },
        showDurationMs = { showMs },
        announceMs = 250L,
        dismissMs = 300L,
    )
}
