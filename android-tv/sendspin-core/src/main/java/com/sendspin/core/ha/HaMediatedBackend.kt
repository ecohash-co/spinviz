package com.sendspin.core.ha

import androidx.annotation.VisibleForTesting
import com.sendspin.logging.SpinLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Home-Assistant-mediated implementation of the multiroom contract for THIS
 * device (an Android TV Sendspin player).
 *
 * Unlike the companion app — which also runs mDNS discovery of other Sendspin players —
 * the TV has no peer discovery. Its world model comes entirely from HA's
 * `/api/states`: every MA-managed `media_player` is a groupable speaker, and
 * this TV finds *itself* among them by name ([resolveSelf]).
 *
 * @param deviceName the Sendspin player name we register with, e.g.
 *   "SpinViz BRAVIA 4K" — used to self-identify our HA entity.
 */
class HaMediatedBackend(
    private val client: HaClient,
    private val deviceName: String,
) : SpeakerGroupBackend, QueueBackend {

    private val _players = MutableStateFlow<List<MultiroomPlayer>>(emptyList())
    override val players: StateFlow<List<MultiroomPlayer>> = _players.asStateFlow()

    private val _selfEntityId = MutableStateFlow<String?>(null)
    override val selfEntityId: StateFlow<String?> = _selfEntityId.asStateFlow()

    /** Last raw HA fetch, for [groupMembers] lookups. */
    @Volatile private var lastStates: List<HaPlayerState> = emptyList()

    val isConfigured: Boolean get() = client.isConfigured

    override suspend fun refresh() {
        val states = client.fetchStates() ?: return
        lastStates = states

        val self = resolveSelf(deviceName, states)
        _selfEntityId.value = self?.entityId
        val selfId = self?.entityId
        val selfGroup = self?.groupMembers?.toSet() ?: emptySet()

        val ma = states.filter { it.isMaManaged }
        // Fall back to any media_player when no entity advertises mass_player_type
        // (e.g. a slimmed HA where the attribute is absent) so the panel isn't empty.
        val source = if (ma.isNotEmpty()) ma else states

        val mapped = source.map { hs ->
            val isSelf = hs.entityId == selfId
            MultiroomPlayer(
                entityId = hs.entityId,
                displayName = hs.friendlyName,
                volume = hs.volumeLevel,
                isInGroup = isSelf || selfGroup.contains(hs.entityId),
                isPlaying = hs.state == "playing",
                isSelf = isSelf,
                state = hs.state,
            )
        }.sortedWith(compareByDescending<MultiroomPlayer> { it.isSelf }.thenBy { it.displayName.lowercase() })

        _players.value = mapped
        SpinLog.i(
            TAG,
            "HA refresh: self=$selfId, group=${selfGroup.size}, players=${mapped.size} " +
                "(${mapped.count { it.isInGroup }} in group)"
        )
    }

    override suspend fun join(leader: String, members: List<String>) {
        // Optimistic: flag members as grouped until the next refresh confirms.
        _players.value = _players.value.map {
            if (it.entityId in members || it.entityId == leader) it.copy(isInGroup = true) else it
        }
        client.callService(
            "media_player", "join",
            mapOf("entity_id" to leader, "group_members" to members),
        )
        refresh()
    }

    override suspend fun unjoin(entity: String) {
        _players.value = _players.value.map {
            if (it.entityId == entity) it.copy(isInGroup = false) else it
        }
        client.callService("media_player", "unjoin", mapOf("entity_id" to entity))
        refresh()
    }

    override suspend fun setGroupVolume(entity: String, volume: Float) {
        val v = volume.coerceIn(0f, 1f)
        _players.value = _players.value.map {
            if (it.entityId == entity) it.copy(volume = v) else it
        }
        client.callService(
            "media_player", "volume_set",
            mapOf("entity_id" to entity, "volume_level" to v.toDouble()),
        )
    }

    override fun groupMembers(entity: String): List<String> =
        lastStates.firstOrNull { it.entityId == entity }?.groupMembers ?: emptyList()

    override suspend fun getQueue(entity: String): QueueSnapshot? {
        val body = client.callServiceWithResponse(
            "music_assistant", "get_queue",
            mapOf("entity_id" to entity),
        ) ?: return null
        return parseQueue(body, entity)
    }

    companion object {
        private const val TAG = "HaMediatedBackend"

        /**
         * Map this device's Sendspin name to its HA `media_player` entity.
         *
         * Music Assistant frequently leaves stale duplicate entities behind on
         * re-pairing (`_2`/`_3`/`_4` suffixes) — those report `unavailable`. We
         * prefer AVAILABLE candidates, then SpinViz/Sendspin-branded slugs, then
         * the shortest (most specific) slug. Falls back to a friendly-name prefix.
         *
         * Ported from the companion app's `matchMdnsToEntity`, hardened for stale dupes.
         */
        @VisibleForTesting
        fun resolveSelf(deviceName: String, all: List<HaPlayerState>): HaPlayerState? {
            val slug = deviceName.lowercase().replace('-', '_').replace(' ', '_')
            val nameLower = deviceName.lowercase().replace('-', ' ')
            // Only consider MA-managed players; fall back to all if none are tagged.
            val ma = all.filter { it.isMaManaged }.ifEmpty { all }

            // Gather candidates across all match tiers (exact slug → slug prefix →
            // friendly-name prefix), deduped in priority order.
            val candidates = LinkedHashSet<HaPlayerState>()
            candidates += ma.filter { it.slug == slug }
            candidates += ma.filter { it.slug.startsWith("${slug}_") }
            candidates += ma.filter { it.friendlyName.lowercase().startsWith(nameLower) }
            if (candidates.isEmpty()) return null

            // Prefer AVAILABLE entities so MA's stale `_2`/`_3` duplicates (which
            // report `unavailable`) never win over the live one. Within the pool,
            // prefer a SpinViz/Sendspin-branded slug, then the shortest (most
            // specific) slug.
            val pool = candidates.filter { it.isAvailable }.ifEmpty { candidates.toList() }
            pool.firstOrNull { it.slug.contains("spinviz") || it.slug.contains("sendspin") }
                ?.let { return it }
            return pool.minByOrNull { it.slug.length }
        }

        /**
         * Parse a `music_assistant.get_queue` response into a [QueueSnapshot].
         *
         * HA wraps service responses as `{"changed_states":[…],
         * "service_response":{ "<entity_id>": { …queue… } }}`. Each queue object
         * carries `current_index`, `elapsed_time` and either a full `items` array
         * OR — as the live MA-over-HA-REST response actually does — `items` as an
         * INT count plus `current_item`/`next_item` only (the full list isn't
         * exposed over REST). In the count-only case we synthesise an "Up Next"
         * view from `current_item` (marked current) + `next_item`, surfacing the
         * server's total count. We parse defensively so a server field rename
         * degrades to a partial view rather than a crash.
         */
        @VisibleForTesting
        fun parseQueue(body: String, entityId: String): QueueSnapshot? {
            val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val response = root.optJSONObject("service_response") ?: root

            // Prefer the requested entity; otherwise take the first object value.
            val queue: JSONObject = response.optJSONObject(entityId)
                ?: run {
                    val keys = response.keys()
                    var found: JSONObject? = null
                    while (keys.hasNext()) {
                        val v = response.opt(keys.next())
                        if (v is JSONObject) { found = v; break }
                    }
                    found
                } ?: return null

            val elapsedMs = (queue.optDouble("elapsed_time", 0.0) * 1000).toLong()
            val queueName = queue.optString("name", "").ifBlank { null }

            val itemsArr: JSONArray? = queue.optJSONArray("items")
            val items = ArrayList<QueueItem>()
            // currentIndex is a LIST position into `items` (what QueueOverlay
            // highlights), not necessarily MA's absolute queue index.
            var currentIndex: Int

            if (itemsArr != null) {
                for (i in 0 until itemsArr.length()) {
                    val it = itemsArr.optJSONObject(i) ?: continue
                    items.add(parseQueueItem(it, i))
                }
                currentIndex = queue.optInt("current_index", -1)
            } else {
                // No array — the live shape. Synthesise current_item + next_item.
                val current = queue.optJSONObject("current_item")
                val next = queue.optJSONObject("next_item")
                current?.let { items.add(parseQueueItem(it, items.size)) }
                // current_item, when present, is the first synthesised row.
                currentIndex = if (current != null) 0 else -1
                next?.let { items.add(parseQueueItem(it, items.size)) }
            }

            // `items` may be a plain count (the live shape) rather than a list;
            // optInt reads that int, and is the authoritative queue length.
            val totalItems = maxOf(items.size, queue.optInt("items", items.size))

            return QueueSnapshot(
                entityId = entityId,
                queueName = queueName,
                currentIndex = currentIndex,
                elapsedTimeMs = elapsedMs,
                items = items,
                totalItems = totalItems,
            )
        }

        private fun parseQueueItem(item: JSONObject, index: Int): QueueItem {
            // Track detail may live under media_item, or inline on the item.
            val media = item.optJSONObject("media_item") ?: item
            val title = firstNonBlank(
                media.optString("name", ""),
                item.optString("name", ""),
                item.optString("title", ""),
            ) ?: "Unknown"

            val artist = firstNonBlank(
                artistsToString(media.optJSONArray("artists")),
                media.optString("artist", ""),
                item.optString("artist", ""),
            )

            val album = firstNonBlank(
                media.optJSONObject("album")?.optString("name", ""),
                media.optString("album", ""),
            )

            // Duration is seconds in MA models; guard against ms-shaped values too.
            val durSec = item.optDouble("duration", media.optDouble("duration", 0.0))
            val durationMs = (durSec * 1000).toLong()

            val id = firstNonBlank(
                item.optString("queue_item_id", ""),
                item.optString("item_id", ""),
            )

            return QueueItem(
                queueItemId = id,
                title = title,
                artist = artist,
                album = album,
                durationMs = durationMs,
                index = item.optInt("index", index),
            )
        }

        private fun artistsToString(arr: JSONArray?): String {
            if (arr == null || arr.length() == 0) return ""
            val names = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                when (val v = arr.opt(i)) {
                    is JSONObject -> v.optString("name", "").takeIf { it.isNotBlank() }?.let(names::add)
                    is String -> v.takeIf { it.isNotBlank() }?.let(names::add)
                }
            }
            return names.joinToString(", ")
        }

        private fun firstNonBlank(vararg candidates: String?): String? =
            candidates.firstOrNull { !it.isNullOrBlank() }
    }
}
