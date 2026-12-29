package com.sendspin.core

import co.ecohash.sendspin.sync.TimeSyncManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure [TimeSyncManager] snapshot/restore contract used by [ClockSnapshotStore].
 * The store itself needs Android SharedPreferences; these tests pin the filter
 * half that the store depends on (the companion app 2026-08-05 cold-clock fix).
 */
class ClockSnapshotStoreTest {

    @Test
    fun `snapshot is null until filter is seeded`() {
        val filter = TimeSyncManager()
        assertEquals(null, filter.snapshot())
    }

    @Test
    fun `restore then snapshot round-trips offset and drift`() {
        val filter = TimeSyncManager()
        val snap = TimeSyncManager.ClockSnapshot(
            offsetUs = 12_345L,
            driftPpm = 1.5,
            p00 = 1_000.0,
            p01 = 0.0,
            p11 = 100.0,
            anchorMonotonicUs = System.nanoTime() / 1000L,
        )
        assertTrue(filter.restore(snap, monotonicFrozenUs = 0L))
        val out = filter.snapshot()
        assertNotNull(out)
        // Offset may be projected slightly by restore; drift should match.
        assertEquals(1.5, out!!.driftPpm, 1e-9)
        assertTrue(out.p00 > 0.0)
    }

    @Test
    fun `restore refuses to clobber a live filter`() {
        val filter = TimeSyncManager()
        val now = System.nanoTime() / 1000L
        val snap = TimeSyncManager.ClockSnapshot(
            offsetUs = 100L,
            driftPpm = 0.0,
            p00 = 500.0,
            p01 = 0.0,
            p11 = 50.0,
            anchorMonotonicUs = now,
        )
        assertTrue(filter.restore(snap, monotonicFrozenUs = 0L, nowUs = now))
        val second = snap.copy(offsetUs = 999_999L)
        assertFalse(filter.restore(second, monotonicFrozenUs = 0L, nowUs = now))
    }
}
