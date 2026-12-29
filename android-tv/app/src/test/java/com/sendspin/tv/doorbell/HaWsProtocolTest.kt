package com.sendspin.tv.doorbell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HaWsProtocolTest {

    private val watched = setOf("binary_sensor.front_door_ding")

    @Test
    fun `backoff doubles then caps at 30s`() {
        assertEquals(1_000L, HaWsProtocol.backoffMs(1))
        assertEquals(2_000L, HaWsProtocol.backoffMs(2))
        assertEquals(4_000L, HaWsProtocol.backoffMs(3))
        assertEquals(8_000L, HaWsProtocol.backoffMs(4))
        assertEquals(16_000L, HaWsProtocol.backoffMs(5))
        assertEquals(30_000L, HaWsProtocol.backoffMs(6))
        assertEquals(30_000L, HaWsProtocol.backoffMs(20))
        assertEquals(1_000L, HaWsProtocol.backoffMs(0))
    }

    @Test
    fun `reconnect delay adds jitter and still respects cap`() {
        assertEquals(1_250L, HaWsProtocol.reconnectDelayMs(1, jitterMs = 250))
        assertEquals(30_000L, HaWsProtocol.reconnectDelayMs(6, jitterMs = 10_000))
        assertEquals(1_000L, HaWsProtocol.reconnectDelayMs(1, jitterMs = -5))
    }

    @Test
    fun `max jitter is a quarter of backoff`() {
        assertEquals(250L, HaWsProtocol.maxJitterMs(1))
        assertEquals(7_500L, HaWsProtocol.maxJitterMs(6))
    }

    @Test
    fun `auth_required and auth_ok and auth_invalid`() {
        assertEquals(
            HaWsProtocol.Decision.SendAuth,
            HaWsProtocol.interpret("""{"type":"auth_required"}""", watched),
        )
        assertEquals(
            HaWsProtocol.Decision.Subscribe,
            HaWsProtocol.interpret("""{"type":"auth_ok","ha_version":"2024.1"}""", watched),
        )
        assertEquals(
            HaWsProtocol.Decision.AuthInvalid,
            HaWsProtocol.interpret("""{"type":"auth_invalid","message":"Invalid access token"}""", watched),
        )
    }

    @Test
    fun `malformed and unexpected types are ignored`() {
        assertEquals(HaWsProtocol.Decision.Ignore, HaWsProtocol.interpret("{not json", watched))
        assertEquals(HaWsProtocol.Decision.Ignore, HaWsProtocol.interpret("", watched))
        assertEquals(HaWsProtocol.Decision.Ignore, HaWsProtocol.interpret("""{"type":"pong"}""", watched))
        assertEquals(HaWsProtocol.Decision.Ignore, HaWsProtocol.interpret("""{"type":"result","success":false,"id":1}""", watched))
        assertEquals(HaWsProtocol.Decision.Ignore, HaWsProtocol.interpret("""{"no":"type"}""", watched))
    }

    @Test
    fun `event for watched entity is a doorbell`() {
        val json = """
            {
              "type":"event",
              "event":{
                "event_type":"state_changed",
                "data":{
                  "entity_id":"binary_sensor.front_door_ding",
                  "old_state":{"state":"off"},
                  "new_state":{"state":"on"}
                }
              }
            }
        """.trimIndent()
        val d = HaWsProtocol.interpret(json, watched)
        assertTrue(d is HaWsProtocol.Decision.Event)
        assertEquals("binary_sensor.front_door_ding", (d as HaWsProtocol.Decision.Event).ding.entityId)
    }

    @Test
    fun `event for unwatched entity is ignored`() {
        val json = """
            {
              "type":"event",
              "event":{
                "event_type":"state_changed",
                "data":{
                  "entity_id":"light.kitchen",
                  "old_state":{"state":"off"},
                  "new_state":{"state":"on"}
                }
              }
            }
        """.trimIndent()
        assertEquals(HaWsProtocol.Decision.Ignore, HaWsProtocol.interpret(json, watched))
    }

    @Test
    fun `auth payload contains token but secret detector flags log lines`() {
        val token = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.secret"
        val payload = HaWsProtocol.authPayload(token)
        assertTrue(payload.contains("\"type\":\"auth\""))
        assertTrue(payload.contains(token))
        assertTrue(HaWsProtocol.messageLooksLikeSecret(payload, token))
        assertFalse(HaWsProtocol.messageLooksLikeSecret("auth sent", token))
        assertFalse(HaWsProtocol.messageLooksLikeSecret("connecting ws://ha/api/websocket", token))
    }

    @Test
    fun `subscribe payload uses incrementing ids`() {
        val p = HaWsProtocol.subscribePayload(7, "state_changed")
        assertTrue(p.contains("\"id\":7"))
        assertTrue(p.contains("subscribe_events"))
        assertTrue(p.contains("state_changed"))
    }
}
