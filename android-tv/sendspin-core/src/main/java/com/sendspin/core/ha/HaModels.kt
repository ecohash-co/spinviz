package com.sendspin.core.ha

import kotlinx.coroutines.flow.StateFlow

/**
 * Home-Assistant-mediated multiroom contract.
 *
 * Group membership + the play queue are NOT expressible in Sendspin v1 (only a
 * server-defined `switch` cycles pre-baked groups), so these features ride a
 * side-channel through Home Assistant's REST API:
 *   - `media_player.join` / `unjoin` / `volume_set`   → speaker grouping
 *   - `music_assistant.get_queue`                      → queue view
 *   - `GET /api/states`                                → player + group state
 *
 * The interfaces below are the platform-neutral contract; [HaMediatedBackend]
 * is the Android/Kotlin implementation. tvOS mirrors the same shapes so the two
 * clients stay behaviourally identical.
 */

/** A Music-Assistant-managed speaker as surfaced for the group UI. */
data class MultiroomPlayer(
    /** PRIMARY KEY — HA entity_id, e.g. "media_player.kitchen_spinviz". */
    val entityId: String,
    /** HA friendly_name, e.g. "Kitchen SpinViz". */
    val displayName: String,
    /** HA volume_level, 0.0-1.0. */
    val volume: Float = 1.0f,
    /** True when this entity is in *this device's* sync group. */
    val isInGroup: Boolean = false,
    /** HA state == "playing". */
    val isPlaying: Boolean = false,
    /** This is the current device (the TV we're running on). */
    val isSelf: Boolean = false,
    /** Raw HA state string ("playing", "idle", "off", "unavailable", …). */
    val state: String = "unknown",
)

/**
 * Parsed HA `media_player.*` entity — the intermediate representation between
 * raw `/api/states` JSON and [MultiroomPlayer].
 */
data class HaPlayerState(
    val entityId: String,
    /** entity_id without the "media_player." prefix. */
    val slug: String,
    val friendlyName: String,
    val volumeLevel: Float,
    /** "playing", "idle", "paused", "off", "unavailable", … */
    val state: String,
    /** entity_ids that share this entity's sync group (incl. itself). */
    val groupMembers: List<String>,
    /** Has a `mass_player_type` attribute ⇒ Music-Assistant-managed. */
    val isMaManaged: Boolean = false,
) {
    /** Stale/duplicate MA entities report `unavailable`; prefer the live one. */
    val isAvailable: Boolean get() = state != "unavailable" && state != "unknown"
}

/** A single entry in the active MA queue. */
data class QueueItem(
    val queueItemId: String?,
    val title: String,
    val artist: String?,
    val album: String?,
    val durationMs: Long,
    /** Position in the queue (0-based) when the server provides it, else -1. */
    val index: Int,
)

/** Snapshot of a player's active queue from `music_assistant.get_queue`. */
data class QueueSnapshot(
    val entityId: String,
    val queueName: String?,
    /** 0-based index of the currently-playing item, or -1 if unknown. */
    val currentIndex: Int,
    val elapsedTimeMs: Long,
    val items: List<QueueItem>,
    /** Total item count reported by the server (may exceed [items].size). */
    val totalItems: Int,
)

/**
 * Speaker/group management via HA `media_player.*`. All ids are HA entity_ids.
 */
interface SpeakerGroupBackend {
    /** Canonical, self-resolved player list (self flagged, group membership set). */
    val players: StateFlow<List<MultiroomPlayer>>

    /** This device's own HA entity_id once resolved (null until first refresh). */
    val selfEntityId: StateFlow<String?>

    /** Re-fetch `/api/states`, re-resolve self, rebuild [players]. */
    suspend fun refresh()

    /** Add [members] to [leader]'s sync group (HA `media_player.join`). */
    suspend fun join(leader: String, members: List<String>)

    /** Remove [entity] from its sync group (HA `media_player.unjoin`). */
    suspend fun unjoin(entity: String)

    /** Set [entity]'s volume, 0.0-1.0 (HA `media_player.volume_set`). */
    suspend fun setGroupVolume(entity: String, volume: Float)

    /** Members of [entity]'s group from the most recent refresh. */
    fun groupMembers(entity: String): List<String>
}

/** Active-queue read access via `music_assistant.get_queue`. */
interface QueueBackend {
    /** Fetch [entity]'s active queue, or null when unavailable/not configured. */
    suspend fun getQueue(entity: String): QueueSnapshot?
}
