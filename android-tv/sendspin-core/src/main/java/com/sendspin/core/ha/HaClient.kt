package com.sendspin.core.ha

import androidx.annotation.VisibleForTesting
import com.sendspin.core.jsonObjectOf
import com.sendspin.logging.SpinLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Thin, robust HTTP transport for the Home Assistant REST API.
 *
 * Pure request builders + parsers live in the companion so they can be unit
 * tested without a live server; the instance methods add OkHttp execution,
 * timeouts, bearer auth and error handling on top.
 *
 * Ported/generalised from the companion app's `SendspinManager` HA helpers (callHaService
 * / fetchHaPlayerStates), extracted here so tvOS can mirror the same contract.
 */
class HaClient(
    baseUrl: String,
    private val token: String,
    private val http: OkHttpClient = defaultHttpClient(),
) {
    /** Normalised base URL with no trailing slash, e.g. "http://host:8123". */
    val base: String = normalizeBaseUrl(baseUrl)

    val isConfigured: Boolean get() = base.isNotBlank() && token.isNotBlank()

    /** GET /api/states → parsed media_player entities (null on transport error). */
    suspend fun fetchStates(): List<HaPlayerState>? {
        if (!isConfigured) {
            SpinLog.w(TAG, "HA not configured; skipping /api/states")
            return null
        }
        return try {
            withContext(Dispatchers.IO) {
                http.newCall(buildStatesRequest(base, token)).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        SpinLog.e(TAG, "/api/states failed: ${resp.code}")
                        return@withContext null
                    }
                    val body = resp.body?.string() ?: return@withContext null
                    parseStates(body)
                }
            }
        } catch (e: Exception) {
            SpinLog.e(TAG, "/api/states error: ${e.message}", e)
            null
        }
    }

    /** POST a fire-and-forget service call. Returns true on 2xx. */
    suspend fun callService(domain: String, service: String, data: Map<String, Any?>): Boolean {
        if (!isConfigured) {
            SpinLog.w(TAG, "HA not configured; skipping $domain.$service")
            return false
        }
        return try {
            withContext(Dispatchers.IO) {
                val req = buildServiceRequest(base, token, domain, service, jsonOf(data), withResponse = false)
                http.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        SpinLog.i(TAG, "$domain.$service ok")
                        true
                    } else {
                        SpinLog.e(TAG, "$domain.$service failed: ${resp.code} ${resp.body?.string()}")
                        false
                    }
                }
            }
        } catch (e: Exception) {
            SpinLog.e(TAG, "$domain.$service error: ${e.message}", e)
            false
        }
    }

    /** POST a service call requesting a response body (`?return_response`). */
    suspend fun callServiceWithResponse(
        domain: String,
        service: String,
        data: Map<String, Any?>,
    ): String? {
        if (!isConfigured) {
            SpinLog.w(TAG, "HA not configured; skipping $domain.$service (response)")
            return null
        }
        return try {
            withContext(Dispatchers.IO) {
                val req = buildServiceRequest(base, token, domain, service, jsonOf(data), withResponse = true)
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        SpinLog.e(TAG, "$domain.$service (response) failed: ${resp.code}")
                        return@withContext null
                    }
                    resp.body?.string()
                }
            }
        } catch (e: Exception) {
            SpinLog.e(TAG, "$domain.$service (response) error: ${e.message}", e)
            null
        }
    }

    companion object {
        private const val TAG = "HaClient"
        private val JSON = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        /**
         * Accept "homeassistant.local", "host:8123", or a full "http(s)://…" URL.
         * Bare hosts default to plain http on the HA port 8123.
         */
        @VisibleForTesting
        fun normalizeBaseUrl(raw: String): String {
            val h = raw.trim()
            if (h.isBlank()) return ""
            return if (h.startsWith("http://") || h.startsWith("https://")) {
                h.trimEnd('/')
            } else {
                val hostPort = h.trimEnd('/')
                if (hostPort.contains(":")) "http://$hostPort" else "http://$hostPort:8123"
            }
        }

        @VisibleForTesting
        fun buildStatesRequest(base: String, token: String): Request =
            Request.Builder()
                .url("$base/api/states")
                .header("Authorization", "Bearer $token")
                .get()
                .build()

        /**
         * GET `/api/camera_proxy/{entity_id}` — single snapshot (Issue 7).
         * Prefer this for ~1 Hz poll fallback.
         */
        @VisibleForTesting
        fun buildCameraProxyRequest(base: String, token: String, entityId: String): Request {
            val entity = entityId.trim()
            return Request.Builder()
                .url("$base/api/camera_proxy/$entity")
                .header("Authorization", "Bearer $token")
                .header("Accept", "image/jpeg")
                .get()
                .build()
        }

        /**
         * GET same camera_proxy path asking for MJPEG multipart stream (phase 1b).
         * Servers that only support stills still return a single JPEG — callers
         * should inspect Content-Type and fall back to snapshot poll.
         */
        @VisibleForTesting
        fun buildCameraProxyStreamRequest(base: String, token: String, entityId: String): Request {
            val entity = entityId.trim()
            return Request.Builder()
                .url("$base/api/camera_proxy/$entity")
                .header("Authorization", "Bearer $token")
                .header("Accept", "multipart/x-mixed-replace, image/jpeg, */*")
                .get()
                .build()
        }

        /** Absolute camera_proxy URL for an entity (no auth — use request builders). */
        fun cameraProxyUrl(base: String, entityId: String): String {
            val b = normalizeBaseUrl(base)
            val entity = entityId.trim()
            return "$b/api/camera_proxy/$entity"
        }

        @VisibleForTesting
        fun buildServiceRequest(
            base: String,
            token: String,
            domain: String,
            service: String,
            jsonBody: String,
            withResponse: Boolean,
        ): Request {
            val suffix = if (withResponse) "?return_response" else ""
            return Request.Builder()
                .url("$base/api/services/$domain/$service$suffix")
                .header("Authorization", "Bearer $token")
                .header("Content-Type", "application/json")
                .post(jsonBody.toRequestBody(JSON))
                .build()
        }

        /** Serialise a service-data map to JSON, recursively expanding nested values. */
        @VisibleForTesting
        fun jsonOf(data: Map<String, Any?>): String = jsonObjectOf(data).toString()

        /**
         * Parse the `/api/states` array into MA-relevant media_player entities.
         * Non-media_player entities and nameless entities are dropped.
         */
        @VisibleForTesting
        fun parseStates(body: String): List<HaPlayerState> {
            val states = JSONArray(body)
            val out = ArrayList<HaPlayerState>(states.length())
            for (i in 0 until states.length()) {
                val entity = states.optJSONObject(i) ?: continue
                val entityId = entity.optString("entity_id", "")
                if (!entityId.startsWith("media_player.")) continue

                val attrs = entity.optJSONObject("attributes") ?: JSONObject()
                val friendlyName = attrs.optString("friendly_name", "")
                if (friendlyName.isBlank() || friendlyName == "?") continue

                val members = ArrayList<String>()
                attrs.optJSONArray("group_members")?.let { arr ->
                    for (j in 0 until arr.length()) arr.optString(j).takeIf { it.isNotBlank() }?.let(members::add)
                }

                out.add(
                    HaPlayerState(
                        entityId = entityId,
                        slug = entityId.removePrefix("media_player."),
                        friendlyName = friendlyName,
                        volumeLevel = attrs.optDouble("volume_level", 1.0).toFloat(),
                        state = entity.optString("state", "unknown"),
                        groupMembers = members,
                        isMaManaged = attrs.has("mass_player_type"),
                    )
                )
            }
            return out
        }
    }
}
