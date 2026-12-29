package com.sendspin.visualizer

import org.junit.Assert.assertEquals
import org.junit.Test

class CinematicResolutionTest {

    @Test fun `Shield 4K uses native pixels capped at 3840x2160`() {
        assertEquals(
            3840 to 2160,
            CinematicResolution.choose(3840, 2160, "mdarcy tegra NVIDIA SHIELD Android TV"),
        )
    }

    @Test fun `Shield on 1080p display stays 1080p`() {
        assertEquals(
            1920 to 1080,
            CinematicResolution.choose(1920, 1080, "darcy"),
        )
    }

    @Test fun `sif tube is HIGH`() {
        assertEquals(
            3840 to 2160,
            CinematicResolution.choose(3840, 2160, "sif"),
        )
    }

    @Test fun `nvidia shield phrase is HIGH`() {
        assertEquals(
            2560 to 1440,
            CinematicResolution.choose(2560, 1440, "nvidia shield"),
        )
    }

    @Test fun `mt5895 BRAVIA is 720p even on a 4K panel`() {
        assertEquals(
            1280 to 720,
            CinematicResolution.choose(3840, 2160, "mt5895 mali-g52"),
        )
    }

    @Test fun `Amlogic s905 is LOW`() {
        assertEquals(
            1280 to 720,
            CinematicResolution.choose(1920, 1080, "s905x4"),
        )
    }

    @Test fun `unknown 4K-class display is 1080p`() {
        assertEquals(
            1920 to 1080,
            CinematicResolution.choose(3840, 2160, "unknown-board"),
        )
    }

    @Test fun `unknown small display is 720p`() {
        assertEquals(
            1280 to 720,
            CinematicResolution.choose(1280, 720, "foo"),
        )
    }

    @Test fun `HIGH with unread display size falls back to 1080p`() {
        assertEquals(
            1920 to 1080,
            CinematicResolution.choose(0, 0, "tegra"),
        )
    }
}
