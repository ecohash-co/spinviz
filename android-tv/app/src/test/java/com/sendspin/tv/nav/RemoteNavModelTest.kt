package com.sendspin.tv.nav

import com.sendspin.core.SendspinClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteNavModelTest {

    @Test
    fun `short center is play pause`() {
        assertEquals(
            RemoteNavModel.CenterReleaseAction.PLAY_PAUSE,
            RemoteNavModel.centerReleaseAction(heldMs = 100),
        )
        assertEquals(
            RemoteNavModel.CenterReleaseAction.PLAY_PAUSE,
            RemoteNavModel.centerReleaseAction(heldMs = RemoteNavModel.LONG_PRESS_MS - 1),
        )
    }

    @Test
    fun `long center opens menu`() {
        assertEquals(
            RemoteNavModel.CenterReleaseAction.OPEN_MENU,
            RemoteNavModel.centerReleaseAction(heldMs = RemoteNavModel.LONG_PRESS_MS),
        )
        assertEquals(
            RemoteNavModel.CenterReleaseAction.OPEN_MENU,
            RemoteNavModel.centerReleaseAction(heldMs = 2000),
        )
    }

    @Test
    fun `expanded short center activates focused control`() {
        assertEquals(
            RemoteNavModel.CenterReleaseAction.ACTIVATE_FOCUSED,
            RemoteNavModel.centerReleaseAction(heldMs = 100, controlsExpanded = true),
        )
        assertEquals(
            RemoteNavModel.CenterReleaseAction.ACTIVATE_FOCUSED,
            RemoteNavModel.centerReleaseAction(
                heldMs = RemoteNavModel.LONG_PRESS_MS - 1,
                controlsExpanded = true,
            ),
        )
    }

    @Test
    fun `expanded long center opens menu and does not activate`() {
        assertEquals(
            RemoteNavModel.CenterReleaseAction.OPEN_MENU,
            RemoteNavModel.centerReleaseAction(
                heldMs = RemoteNavModel.LONG_PRESS_MS,
                controlsExpanded = true,
            ),
        )
        assertEquals(
            RemoteNavModel.CenterReleaseAction.OPEN_MENU,
            RemoteNavModel.centerReleaseAction(heldMs = 2000, controlsExpanded = true),
        )
    }

    @Test
    fun `idle OK starts demo only while advertising`() {
        assertEquals(
            RemoteNavModel.IdleOkAction.START_DEMO,
            RemoteNavModel.idleOkAction(
                SendspinClient.ConnectionState.ADVERTISING,
                demoActive = false,
            ),
        )
        assertEquals(
            RemoteNavModel.IdleOkAction.PLAY_PAUSE,
            RemoteNavModel.idleOkAction(
                SendspinClient.ConnectionState.CONNECTED,
                demoActive = false,
            ),
        )
        assertEquals(
            RemoteNavModel.IdleOkAction.PLAY_PAUSE,
            RemoteNavModel.idleOkAction(
                SendspinClient.ConnectionState.PLAYING,
                demoActive = false,
            ),
        )
        assertEquals(
            RemoteNavModel.IdleOkAction.PLAY_PAUSE,
            RemoteNavModel.idleOkAction(
                SendspinClient.ConnectionState.CONNECTING,
                demoActive = false,
            ),
        )
        assertEquals(
            RemoteNavModel.IdleOkAction.PLAY_PAUSE,
            RemoteNavModel.idleOkAction(
                SendspinClient.ConnectionState.ERROR,
                demoActive = false,
            ),
        )
    }

    @Test
    fun `idle OK toggles demo pause while demo is active`() {
        for (state in SendspinClient.ConnectionState.entries) {
            assertEquals(
                "demo active must toggle pause regardless of $state",
                RemoteNavModel.IdleOkAction.TOGGLE_DEMO_PAUSE,
                RemoteNavModel.idleOkAction(state, demoActive = true),
            )
        }
    }

    @Test
    fun `volume keys consume only while connected or playing`() {
        assertTrue(
            RemoteNavModel.shouldConsumeVolumeKeys(SendspinClient.ConnectionState.CONNECTED),
        )
        assertTrue(
            RemoteNavModel.shouldConsumeVolumeKeys(SendspinClient.ConnectionState.PLAYING),
        )
        assertFalse(
            RemoteNavModel.shouldConsumeVolumeKeys(SendspinClient.ConnectionState.STOPPED),
        )
        assertFalse(
            RemoteNavModel.shouldConsumeVolumeKeys(SendspinClient.ConnectionState.ADVERTISING),
        )
        assertFalse(
            RemoteNavModel.shouldConsumeVolumeKeys(SendspinClient.ConnectionState.CONNECTING),
        )
        assertFalse(
            RemoteNavModel.shouldConsumeVolumeKeys(SendspinClient.ConnectionState.ERROR),
        )
    }

    @Test
    fun `menu kind is rustFrame-aware`() {
        assertEquals(
            RemoteNavModel.MenuKind.PHOTOS_MENU,
            RemoteNavModel.menuKindForDisplayMode("PHOTOS"),
        )
        assertEquals(
            RemoteNavModel.MenuKind.PHOTOS_MENU,
            RemoteNavModel.menuKindForDisplayMode("photos"),
        )
        assertEquals(
            RemoteNavModel.MenuKind.AMBIENT_MENU,
            RemoteNavModel.menuKindForDisplayMode("AMBIENT"),
        )
        assertEquals(
            RemoteNavModel.MenuKind.AMBIENT_MENU,
            RemoteNavModel.menuKindForDisplayMode("ambient"),
        )
        assertEquals(
            RemoteNavModel.MenuKind.VIBE_BROWSER,
            RemoteNavModel.menuKindForDisplayMode("VISUALIZER"),
        )
        assertEquals(
            RemoteNavModel.MenuKind.VIBE_BROWSER,
            RemoteNavModel.menuKindForDisplayMode("unknown"),
        )
    }

    @Test
    fun `browser long center on preset row favorites`() {
        assertEquals(
            RemoteNavModel.CenterReleaseAction.TOGGLE_FAVORITE,
            RemoteNavModel.browserCenterAction(heldMs = 800, onPresetRow = true),
        )
        assertEquals(
            RemoteNavModel.CenterReleaseAction.PLAY_PAUSE,
            RemoteNavModel.browserCenterAction(heldMs = 100, onPresetRow = true),
        )
        // Non-preset rows never favorite on long press.
        assertEquals(
            RemoteNavModel.CenterReleaseAction.PLAY_PAUSE,
            RemoteNavModel.browserCenterAction(heldMs = 800, onPresetRow = false),
        )
    }

    @Test
    fun `photos menu rows clamp and cycle`() {
        assertEquals(0, RemoteNavModel.prevPhotosMenuRow(0))
        assertEquals(1, RemoteNavModel.nextPhotosMenuRow(0))
        assertEquals(3, RemoteNavModel.nextPhotosMenuRow(3))
        assertEquals(2, RemoteNavModel.prevPhotosMenuRow(3))
        assertEquals(RemoteNavModel.PHOTOS_MENU_ROWS, 4)
    }

    @Test
    fun `ambient menu rows clamp`() {
        assertEquals(0, RemoteNavModel.prevAmbientMenuRow(0))
        assertEquals(1, RemoteNavModel.nextAmbientMenuRow(0))
        assertEquals(2, RemoteNavModel.nextAmbientMenuRow(2))
        assertEquals(1, RemoteNavModel.prevAmbientMenuRow(2))
        assertEquals(RemoteNavModel.AMBIENT_MENU_ROWS, 3)
    }

    @Test
    fun `channel index cycles with wrap`() {
        assertEquals(0, RemoteNavModel.cycleChannelIndex(0, 0, 1))
        assertEquals(1, RemoteNavModel.cycleChannelIndex(0, 3, 1))
        assertEquals(0, RemoteNavModel.cycleChannelIndex(2, 3, 1))
        assertEquals(2, RemoteNavModel.cycleChannelIndex(0, 3, -1))
    }
}
