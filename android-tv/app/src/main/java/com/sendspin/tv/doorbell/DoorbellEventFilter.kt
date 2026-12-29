package com.sendspin.tv.doorbell

import androidx.annotation.VisibleForTesting
import org.json.JSONObject

/**
 * Pure HA event → [DoorbellEvent] filter (Issue 7).
 *
 * Unit-tested with fixture JSON — no sockets, no Android runtime.
 *
 * Priority:
 * 1. `state_changed` on watched binary sensors → on / detected / active
 * 2. Frigate-style event types when payload mentions a watched entity
 */
object DoorbellEventFilter {

    /** States that count as "someone rang / motion at door". */
    private val ACTIVE_STATES = setOf("on", "detected", "active", "ringing", "occupied")

    /**
     * Parse a full HA websocket envelope (`type=event`) or just the inner
     * `event` object. Returns null when the message is not a ding for [watched].
     */
    fun match(
        messageJson: String,
        watchedEntities: Set<String>,
    ): DoorbellEvent? {
        if (watchedEntities.isEmpty()) return null
        val root = try {
            JSONObject(messageJson)
        } catch (_: Exception) {
            return null
        }
        return matchObject(root, watchedEntities)
    }

    @VisibleForTesting
    fun matchObject(root: JSONObject, watchedEntities: Set<String>): DoorbellEvent? {
        // Envelope: { "type":"event", "event": { ... } }
        val eventObj = when {
            root.has("event") && root.optJSONObject("event") != null ->
                root.getJSONObject("event")
            root.has("event_type") || root.has("data") -> root
            else -> return null
        }

        val eventType = eventObj.optString("event_type", "")
        val data = eventObj.optJSONObject("data") ?: return null

        return when {
            eventType == "state_changed" || data.has("new_state") ->
                matchStateChanged(data, watchedEntities)
            eventType.startsWith("frigate") || eventType.contains("frigate") ->
                matchFrigate(data, watchedEntities, eventType)
            else -> null
        }
    }

    private fun matchStateChanged(
        data: JSONObject,
        watched: Set<String>,
    ): DoorbellEvent? {
        val entityId = data.optString("entity_id", "")
            .ifBlank {
                data.optJSONObject("new_state")?.optString("entity_id", "") ?: ""
            }
            .lowercase()
        if (entityId.isBlank() || entityId !in watched) return null

        val newStateObj = data.optJSONObject("new_state") ?: return null
        val oldStateObj = data.optJSONObject("old_state")
        val newState = newStateObj.optString("state", "").lowercase()
        val oldState = oldStateObj?.optString("state", "")?.lowercase().orEmpty()

        if (newState !in ACTIVE_STATES) return null
        // Ignore sticky "still on" refreshes — only rising edge (or missing old).
        if (oldState.isNotEmpty() && oldState in ACTIVE_STATES) return null

        return DoorbellEvent(
            entityId = entityId,
            newState = newState,
            source = DoorbellEvent.Source.STATE_CHANGED,
        )
    }

    private fun matchFrigate(
        data: JSONObject,
        watched: Set<String>,
        eventType: String,
    ): DoorbellEvent? {
        // Frigate payloads vary; accept if any watched entity id appears in
        // common fields (camera, entity_id, after.camera).
        val candidates = buildList {
            data.optString("entity_id").takeIf { it.isNotBlank() }?.let(::add)
            data.optString("camera").takeIf { it.isNotBlank() }?.let { add("camera.$it"); add(it) }
            data.optJSONObject("after")?.optString("camera")?.takeIf { it.isNotBlank() }?.let {
                add("camera.$it"); add(it)
            }
            data.optString("type").takeIf { it.isNotBlank() }?.let(::add)
        }.map { it.lowercase() }

        val hit = candidates.firstOrNull { it in watched }
            ?: watched.firstOrNull { w -> candidates.any { it.contains(w) || w.contains(it) } }
            ?: return null

        // Prefer "new" / "update" style presence; ignore pure end if we can tell.
        val frigateType = data.optString("type", data.optJSONObject("after")?.optString("type", "") ?: "")
            .lowercase()
        if (frigateType == "end") return null

        return DoorbellEvent(
            entityId = hit,
            newState = frigateType.ifBlank { eventType },
            cameraEntityHint = candidates.firstOrNull { it.startsWith("camera.") },
            source = DoorbellEvent.Source.FRIGATE,
        )
    }
}
