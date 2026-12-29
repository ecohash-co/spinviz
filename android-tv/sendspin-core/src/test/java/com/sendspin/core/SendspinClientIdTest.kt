package com.sendspin.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the SendspinClientId resolver contract (Play data-safety scheme):
 *  1. adopt-persisted always wins,
 *  2. fresh install mints a random MAC-format id and persists it,
 *  3. no hardware identifiers involved (pure JVM test — the resolver core
 *     cannot touch ANDROID_ID by construction).
 */
class SendspinClientIdTest {

    private class FakeStore : SendspinClientId.Store {
        val map = mutableMapOf<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) { map[key] = value }
    }

    private val macRegex = Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")

    @Test
    fun `adopts persisted id unchanged`() {
        val store = FakeStore()
        store.map[SendspinClientId.KEY_CLIENT_ID] = "AA:BB:CC:DD:EE:FF"
        assertEquals("AA:BB:CC:DD:EE:FF", SendspinClientId.resolve(store))
        // Nothing rewritten.
        assertEquals(1, store.map.size)
    }

    @Test
    fun `fresh install mints MAC-format id and persists it`() {
        val store = FakeStore()
        val id = SendspinClientId.resolve(store)
        assertTrue("expected MAC format, got $id", macRegex.matches(id))
        assertEquals(id, store.map[SendspinClientId.KEY_CLIENT_ID])
    }

    @Test
    fun `resolve is idempotent across calls`() {
        val store = FakeStore()
        val first = SendspinClientId.resolve(store)
        assertEquals(first, SendspinClientId.resolve(store))
        assertEquals(first, SendspinClientId.resolve(store))
    }

    @Test
    fun `two fresh stores mint different ids`() {
        // Random-mint, not device-derived: two identical TVs must NOT collide
        // (the reason Settings.Global.DEVICE_NAME derivation was rejected —
        // factory defaults are model strings).
        val a = SendspinClientId.resolve(FakeStore())
        val b = SendspinClientId.resolve(FakeStore())
        assertNotEquals(a, b)
    }

    @Test
    fun `macFromHex renders 12 hex chars as uppercase MAC`() {
        assertEquals("AB:CD:EF:01:23:45", SendspinClientId.macFromHex("abcdef012345deadbeef"))
        assertEquals("00:00:00:00:00:AB", SendspinClientId.macFromHex("ab"))
    }

    @Test
    fun `legacy ANDROID_ID scheme is gone - no adoption of foreign keys`() {
        // The old scheme never persisted anything; a store containing only
        // unrelated keys is a fresh install.
        val store = FakeStore()
        store.map["static_delay_ms_marker"] = "whatever"
        assertNull(store.map[SendspinClientId.KEY_CLIENT_ID])
        val id = SendspinClientId.resolve(store)
        assertTrue(macRegex.matches(id))
    }
}
