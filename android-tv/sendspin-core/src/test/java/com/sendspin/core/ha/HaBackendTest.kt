package com.sendspin.core.ha

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit coverage for the HA-mediated multiroom layer: request construction,
 * `/api/states` parsing (group members), self-identification (incl. stale
 * duplicate entities), and `music_assistant.get_queue` parsing. All from mock
 * JSON — no live server.
 */
class HaBackendTest {

    // ---- Request construction ------------------------------------------------

    @Test fun `normalizeBaseUrl handles bare host, host-port, and full url`() {
        assertEquals("http://homeassistant.local:8123", HaClient.normalizeBaseUrl("homeassistant.local"))
        assertEquals("http://host:8124", HaClient.normalizeBaseUrl("host:8124"))
        assertEquals("https://ha.example.com", HaClient.normalizeBaseUrl("https://ha.example.com/"))
        assertEquals("http://1.2.3.4:8123", HaClient.normalizeBaseUrl("  1.2.3.4  "))
        assertEquals("", HaClient.normalizeBaseUrl(""))
    }

    @Test fun `states request carries bearer auth and correct path`() {
        val req = HaClient.buildStatesRequest("http://ha:8123", "tok123")
        assertEquals("GET", req.method)
        assertEquals("http://ha:8123/api/states", req.url.toString())
        assertEquals("Bearer tok123", req.header("Authorization"))
    }

    @Test fun `camera proxy request carries bearer auth and entity path`() {
        val req = HaClient.buildCameraProxyRequest("http://ha:8123", "tok123", "camera.front_door")
        assertEquals("GET", req.method)
        assertEquals("http://ha:8123/api/camera_proxy/camera.front_door", req.url.toString())
        assertEquals("Bearer tok123", req.header("Authorization"))
        assertEquals("image/jpeg", req.header("Accept"))
        assertEquals(
            "http://ha:8123/api/camera_proxy/camera.front_door",
            HaClient.cameraProxyUrl("http://ha:8123", "camera.front_door"),
        )
    }

    @Test fun `camera proxy stream request prefers multipart accept`() {
        val req = HaClient.buildCameraProxyStreamRequest("http://ha:8123", "tok", "camera.front_door")
        assertEquals("GET", req.method)
        assertEquals("http://ha:8123/api/camera_proxy/camera.front_door", req.url.toString())
        assertEquals("Bearer tok", req.header("Authorization"))
        assertTrue(req.header("Accept")!!.contains("multipart/x-mixed-replace"))
    }

    @Test fun `service request posts json with optional return_response`() {
        val body = HaClient.jsonOf(mapOf("entity_id" to "media_player.self", "group_members" to listOf("media_player.a")))
        val req = HaClient.buildServiceRequest("http://ha:8123", "tok", "media_player", "join", body, withResponse = false)
        assertEquals("POST", req.method)
        assertEquals("http://ha:8123/api/services/media_player/join", req.url.toString())
        assertEquals("Bearer tok", req.header("Authorization"))

        val reqResp = HaClient.buildServiceRequest("http://ha:8123", "tok", "music_assistant", "get_queue", "{}", withResponse = true)
        assertTrue(reqResp.url.toString().endsWith("/api/services/music_assistant/get_queue?return_response"))
    }

    @Test fun `jsonOf expands lists into arrays and drops nulls`() {
        val json = HaClient.jsonOf(mapOf("entity_id" to "x", "members" to listOf("a", "b"), "skip" to null))
        assertTrue(json.contains("\"members\":[\"a\",\"b\"]"))
        assertTrue(json.contains("\"entity_id\":\"x\""))
        assertFalse(json.contains("skip"))
    }

    @Test fun `jsonOf recursively converts nested maps and lists`() {
        val json = HaClient.jsonOf(mapOf("data" to mapOf("locations" to listOf("operator"))))
        assertEquals("{\"data\":{\"locations\":[\"operator\"]}}", json)
        assertFalse(json.contains("="))
    }

    // ---- /api/states parsing -------------------------------------------------

    private val statesJson = """
        [
          {"entity_id":"media_player.kitchen_spinviz","state":"playing",
           "attributes":{"friendly_name":"Kitchen SpinViz","volume_level":0.4,
             "mass_player_type":"player",
             "group_members":["media_player.kitchen_spinviz","media_player.office"]}},
          {"entity_id":"media_player.office","state":"idle",
           "attributes":{"friendly_name":"Office","volume_level":0.8,"mass_player_type":"player",
             "group_members":["media_player.kitchen_spinviz","media_player.office"]}},
          {"entity_id":"media_player.bedroom","state":"off",
           "attributes":{"friendly_name":"Bedroom","volume_level":0.2,"mass_player_type":"player"}},
          {"entity_id":"sensor.temperature","state":"21",
           "attributes":{"friendly_name":"Temp"}},
          {"entity_id":"media_player.nameless","state":"idle","attributes":{"volume_level":0.5}}
        ]
    """.trimIndent()

    @Test fun `parseStates keeps named media_players and drops others`() {
        val players = HaClient.parseStates(statesJson)
        val ids = players.map { it.entityId }
        assertEquals(listOf("media_player.kitchen_spinviz", "media_player.office", "media_player.bedroom"), ids)
        // sensor.* and the nameless media_player are dropped.
        assertFalse(ids.any { it.startsWith("sensor") })
    }

    @Test fun `parseStates extracts group members and attributes`() {
        val kitchen = HaClient.parseStates(statesJson).first { it.entityId == "media_player.kitchen_spinviz" }
        assertEquals("kitchen_spinviz", kitchen.slug)
        assertEquals("Kitchen SpinViz", kitchen.friendlyName)
        assertEquals(0.4f, kitchen.volumeLevel, 0.001f)
        assertEquals("playing", kitchen.state)
        assertTrue(kitchen.isMaManaged)
        assertEquals(
            listOf("media_player.kitchen_spinviz", "media_player.office"),
            kitchen.groupMembers,
        )
        val bedroom = HaClient.parseStates(statesJson).first { it.entityId == "media_player.bedroom" }
        assertTrue(bedroom.groupMembers.isEmpty())
    }

    // ---- Self-identification -------------------------------------------------

    @Test fun `resolveSelf matches this device by slug prefix`() {
        val players = HaClient.parseStates(statesJson)
        val self = HaMediatedBackend.resolveSelf("Kitchen", players)
        assertNotNull(self)
        assertEquals("media_player.kitchen_spinviz", self!!.entityId)
    }

    @Test fun `resolveSelf prefers spinviz-branded slug`() {
        val players = listOf(
            HaPlayerState("media_player.kitchen", "kitchen", "Kitchen", 0.5f, "idle", emptyList(), true),
            HaPlayerState("media_player.kitchen_spinviz", "kitchen_spinviz", "Kitchen SpinViz", 0.5f, "playing", emptyList(), true),
        )
        val self = HaMediatedBackend.resolveSelf("Kitchen SpinViz", players)
        assertEquals("media_player.kitchen_spinviz", self!!.entityId)
    }

    @Test fun `resolveSelf skips stale unavailable duplicate and picks the live one`() {
        // MA left a stale "_2" behind; the base slug entity is unavailable.
        val players = listOf(
            HaPlayerState("media_player.living_room_spinviz", "living_room_spinviz", "Living Room SpinViz", 0.0f, "unavailable", emptyList(), true),
            HaPlayerState("media_player.living_room_spinviz_2", "living_room_spinviz_2", "Living Room SpinViz", 0.6f, "playing",
                listOf("media_player.living_room_spinviz_2"), true),
        )
        val self = HaMediatedBackend.resolveSelf("Living Room SpinViz", players)
        assertNotNull(self)
        assertEquals("media_player.living_room_spinviz_2", self!!.entityId)
        assertTrue(self.isAvailable)
    }

    @Test fun `resolveSelf returns null when nothing matches`() {
        val players = HaClient.parseStates(statesJson)
        assertNull(HaMediatedBackend.resolveSelf("Garage Nonexistent", players))
    }

    // ---- get_queue parsing ---------------------------------------------------

    private val queueJson = """
        {
          "changed_states": [],
          "service_response": {
            "media_player.kitchen_spinviz": {
              "name": "Kitchen",
              "current_index": 1,
              "elapsed_time": 42.5,
              "items": [
                {"queue_item_id":"q0","duration":180.0,
                 "media_item":{"name":"First Song","artists":[{"name":"Artist A"}],"album":{"name":"Album X"}}},
                {"queue_item_id":"q1","duration":200.0,
                 "media_item":{"name":"Second Song","artists":[{"name":"Artist B"},{"name":"Feat C"}]}},
                {"queue_item_id":"q2","name":"Inline Title","artist":"Inline Artist","duration":90.0}
              ]
            }
          }
        }
    """.trimIndent()

    @Test fun `parseQueue reads current index, elapsed and items`() {
        val q = HaMediatedBackend.parseQueue(queueJson, "media_player.kitchen_spinviz")
        assertNotNull(q)
        q!!
        assertEquals("Kitchen", q.queueName)
        assertEquals(1, q.currentIndex)
        assertEquals(42_500L, q.elapsedTimeMs)
        assertEquals(3, q.items.size)
        assertEquals(3, q.totalItems)

        assertEquals("First Song", q.items[0].title)
        assertEquals("Artist A", q.items[0].artist)
        assertEquals("Album X", q.items[0].album)
        assertEquals(180_000L, q.items[0].durationMs)

        // Multiple artists joined.
        assertEquals("Artist B, Feat C", q.items[1].artist)

        // Falls back to inline fields when there's no media_item.
        assertEquals("Inline Title", q.items[2].title)
        assertEquals("Inline Artist", q.items[2].artist)
    }

    @Test fun `parseQueue falls back to first entity when id absent`() {
        val q = HaMediatedBackend.parseQueue(queueJson, "media_player.some_other")
        assertNotNull(q)
        assertEquals(3, q!!.items.size)
    }

    @Test fun `parseQueue tolerates a bare response without wrapper`() {
        val bare = """{"media_player.x":{"current_index":0,"elapsed_time":0,"items":[]}}"""
        val q = HaMediatedBackend.parseQueue(bare, "media_player.x")
        assertNotNull(q)
        assertEquals(0, q!!.currentIndex)
        assertTrue(q.items.isEmpty())
    }

    @Test fun `parseQueue returns null on garbage`() {
        assertNull(HaMediatedBackend.parseQueue("not json", "media_player.x"))
    }

    // The REAL live MA-over-HA-REST shape: `items` is an INT count, and the only
    // renderable tracks are current_item + next_item (the full list is not
    // exposed over REST). Verified against MA 2.9.9.
    private val liveQueueJson = """
        {
          "changed_states": [],
          "service_response": {
            "media_player.kitchen": {
              "queue_id": "upa0",
              "active": true,
              "name": "Kitchen",
              "items": 22,
              "shuffle_enabled": false,
              "repeat_mode": "off",
              "current_index": 3,
              "elapsed_time": 163,
              "current_item": {
                "queue_item_id": "cur",
                "media_item": {
                  "media_type": "track",
                  "uri": "u://1",
                  "name": "Look What You Made Me Do",
                  "artists": [{"name": "Taylor Swift"}],
                  "album": {"name": "reputation"},
                  "duration": 211
                }
              },
              "next_item": {
                "queue_item_id": "nxt",
                "media_item": {
                  "media_type": "track",
                  "uri": "u://2",
                  "name": "Delicate",
                  "artists": [{"name": "Taylor Swift"}],
                  "album": {"name": "reputation"},
                  "duration": 232
                }
              }
            }
          }
        }
    """.trimIndent()

    @Test fun `parseQueue synthesizes current plus next when items is an int count`() {
        val q = HaMediatedBackend.parseQueue(liveQueueJson, "media_player.kitchen")
        assertNotNull(q)
        q!!
        assertEquals("Kitchen", q.queueName)
        // Only current + next are renderable, but the total count is preserved.
        assertEquals(2, q.items.size)
        assertEquals(22, q.totalItems)
        // 163s elapsed → ms.
        assertEquals(163_000L, q.elapsedTimeMs)

        // current_item is first and flagged current (list position 0).
        assertEquals(0, q.currentIndex)
        assertEquals("Look What You Made Me Do", q.items[0].title)
        assertEquals("Taylor Swift", q.items[0].artist)
        assertEquals("reputation", q.items[0].album)
        assertEquals(211_000L, q.items[0].durationMs)

        // next_item follows.
        assertEquals("Delicate", q.items[1].title)
        assertEquals(232_000L, q.items[1].durationMs)
    }

    @Test fun `parseQueue synthesizes a single item when only current_item exists`() {
        val onlyCurrent = """
            {"service_response":{"media_player.kitchen":{
              "name":"Kitchen","items":1,"current_index":0,"elapsed_time":10,
              "current_item":{"queue_item_id":"cur",
                "media_item":{"name":"Solo Track","artists":[{"name":"Someone"}],"duration":100}}
            }}}
        """.trimIndent()
        val q = HaMediatedBackend.parseQueue(onlyCurrent, "media_player.kitchen")
        assertNotNull(q)
        q!!
        assertEquals(1, q.items.size)
        assertEquals(1, q.totalItems)
        assertEquals(0, q.currentIndex)
        assertEquals("Solo Track", q.items[0].title)
        assertEquals("Someone", q.items[0].artist)
    }
}
