package com.sendspin.tv.doorbell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DoorbellEventFilterTest {

    private val watched = setOf(
        "binary_sensor.front_door_ding",
        "binary_sensor.side_door",
        "camera.front_door",
    )

    @Test
    fun `state_changed rising edge on watched entity matches`() {
        val json = """
            {
              "type": "event",
              "event": {
                "event_type": "state_changed",
                "data": {
                  "entity_id": "binary_sensor.front_door_ding",
                  "old_state": {"entity_id":"binary_sensor.front_door_ding","state":"off"},
                  "new_state": {"entity_id":"binary_sensor.front_door_ding","state":"on"}
                }
              }
            }
        """.trimIndent()
        val e = DoorbellEventFilter.match(json, watched)
        assertNotNull(e)
        assertEquals("binary_sensor.front_door_ding", e!!.entityId)
        assertEquals("on", e.newState)
        assertEquals(DoorbellEvent.Source.STATE_CHANGED, e.source)
    }

    @Test
    fun `state_changed detected state matches`() {
        val json = """
            {
              "type": "event",
              "event": {
                "event_type": "state_changed",
                "data": {
                  "entity_id": "binary_sensor.side_door",
                  "old_state": {"state":"off"},
                  "new_state": {"state":"detected"}
                }
              }
            }
        """.trimIndent()
        val e = DoorbellEventFilter.match(json, watched)
        assertNotNull(e)
        assertEquals("binary_sensor.side_door", e!!.entityId)
    }

    @Test
    fun `unwatched entity ignored`() {
        val json = """
            {
              "type": "event",
              "event": {
                "event_type": "state_changed",
                "data": {
                  "entity_id": "binary_sensor.garage",
                  "old_state": {"state":"off"},
                  "new_state": {"state":"on"}
                }
              }
            }
        """.trimIndent()
        assertNull(DoorbellEventFilter.match(json, watched))
    }

    @Test
    fun `feature off empty watch set ignores all`() {
        val json = """
            {
              "type": "event",
              "event": {
                "event_type": "state_changed",
                "data": {
                  "entity_id": "binary_sensor.front_door_ding",
                  "old_state": {"state":"off"},
                  "new_state": {"state":"on"}
                }
              }
            }
        """.trimIndent()
        assertNull(DoorbellEventFilter.match(json, emptySet()))
    }

    @Test
    fun `still-on refresh ignored no rising edge`() {
        val json = """
            {
              "type": "event",
              "event": {
                "event_type": "state_changed",
                "data": {
                  "entity_id": "binary_sensor.front_door_ding",
                  "old_state": {"state":"on"},
                  "new_state": {"state":"on"}
                }
              }
            }
        """.trimIndent()
        assertNull(DoorbellEventFilter.match(json, watched))
    }

    @Test
    fun `off transition ignored`() {
        val json = """
            {
              "type": "event",
              "event": {
                "event_type": "state_changed",
                "data": {
                  "entity_id": "binary_sensor.front_door_ding",
                  "old_state": {"state":"on"},
                  "new_state": {"state":"off"}
                }
              }
            }
        """.trimIndent()
        assertNull(DoorbellEventFilter.match(json, watched))
    }

    @Test
    fun `entity id case insensitive`() {
        val json = """
            {
              "type": "event",
              "event": {
                "event_type": "state_changed",
                "data": {
                  "entity_id": "Binary_Sensor.Front_Door_Ding",
                  "old_state": {"state":"off"},
                  "new_state": {"state":"on"}
                }
              }
            }
        """.trimIndent()
        assertNotNull(DoorbellEventFilter.match(json, watched))
    }

    @Test
    fun `frigate new event with camera matches`() {
        val json = """
            {
              "type": "event",
              "event": {
                "event_type": "frigate/events",
                "data": {
                  "type": "new",
                  "after": {"camera": "front_door", "label": "person"}
                }
              }
            }
        """.trimIndent()
        val e = DoorbellEventFilter.match(json, watched)
        assertNotNull(e)
        assertEquals(DoorbellEvent.Source.FRIGATE, e!!.source)
        assertEquals("camera.front_door", e.cameraEntityHint)
    }

    @Test
    fun `frigate end ignored`() {
        val json = """
            {
              "type": "event",
              "event": {
                "event_type": "frigate/events",
                "data": {
                  "type": "end",
                  "after": {"camera": "front_door"}
                }
              }
            }
        """.trimIndent()
        assertNull(DoorbellEventFilter.match(json, watched))
    }

    @Test
    fun `malformed json returns null`() {
        assertNull(DoorbellEventFilter.match("{not json", watched))
        assertNull(DoorbellEventFilter.match("", watched))
    }

    @Test
    fun `inner event object without envelope works`() {
        val json = """
            {
              "event_type": "state_changed",
              "data": {
                "entity_id": "binary_sensor.front_door_ding",
                "old_state": {"state":"off"},
                "new_state": {"state":"on"}
              }
            }
        """.trimIndent()
        assertNotNull(DoorbellEventFilter.match(json, watched))
    }

    @Test
    fun `unknown entity class is ignored unless watched`() {
        val json = """
            {
              "type": "event",
              "event": {
                "event_type": "state_changed",
                "data": {
                  "entity_id": "light.kitchen",
                  "old_state": {"state":"off"},
                  "new_state": {"state":"on"}
                }
              }
            }
        """.trimIndent()
        assertNull(DoorbellEventFilter.match(json, watched))
        val hit = DoorbellEventFilter.match(json, setOf("light.kitchen"))
        assertNotNull(hit)
        assertEquals("light.kitchen", hit!!.entityId)
    }

    @Test
    fun `sensor and switch classes do not match a doorbell watch set`() {
        for (id in listOf("sensor.front_door_battery", "switch.front_porch_light", "person.maintainer")) {
            val json = """
                {
                  "type":"event",
                  "event":{
                    "event_type":"state_changed",
                    "data":{
                      "entity_id":"$id",
                      "old_state":{"state":"off"},
                      "new_state":{"state":"on"}
                    }
                  }
                }
            """.trimIndent()
            assertNull(id, DoorbellEventFilter.match(json, watched))
        }
    }

    @Test
    fun `ringing and occupied states match`() {
        for (state in listOf("ringing", "occupied", "active")) {
            val json = """
                {
                  "type":"event",
                  "event":{
                    "event_type":"state_changed",
                    "data":{
                      "entity_id":"binary_sensor.front_door_ding",
                      "old_state":{"state":"off"},
                      "new_state":{"state":"$state"}
                    }
                  }
                }
            """.trimIndent()
            val e = DoorbellEventFilter.match(json, watched)
            assertNotNull(state, e)
            assertEquals(state, e!!.newState)
        }
    }

    @Test
    fun `missing new_state or blank entity is ignored`() {
        val noNew = """
            {
              "type":"event",
              "event":{
                "event_type":"state_changed",
                "data":{
                  "entity_id":"binary_sensor.front_door_ding",
                  "old_state":{"state":"off"}
                }
              }
            }
        """.trimIndent()
        assertNull(DoorbellEventFilter.match(noNew, watched))
        val blank = """
            {
              "type":"event",
              "event":{
                "event_type":"state_changed",
                "data":{
                  "entity_id":"",
                  "new_state":{"state":"on"}
                }
              }
            }
        """.trimIndent()
        assertNull(DoorbellEventFilter.match(blank, watched))
    }

    @Test
    fun `frigate event without matching camera is ignored`() {
        val json = """
            {
              "type":"event",
              "event":{
                "event_type":"frigate/events",
                "data":{
                  "type":"new",
                  "after":{"camera":"backyard"}
                }
              }
            }
        """.trimIndent()
        assertNull(DoorbellEventFilter.match(json, watched))
    }
}
