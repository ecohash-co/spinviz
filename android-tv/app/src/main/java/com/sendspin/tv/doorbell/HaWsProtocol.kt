package com.sendspin.tv.doorbell

import androidx.annotation.VisibleForTesting
import org.json.JSONObject

/**
 * Pure HA websocket protocol helpers (Issue 7 hardening).
 *
 * No sockets, no Android — backoff + message dispatch live here so unit tests
 * can pin reconnect/auth behaviour without OkHttp.
 */
internal object HaWsProtocol {

    const val MAX_RECONNECT_MS = 30_000L
    const val BASE_RECONNECT_MS = 1_000L

    sealed class Decision {
        object SendAuth : Decision()
        object Subscribe : Decision()
        object AuthInvalid : Decision()
        data class Event(val ding: DoorbellEvent) : Decision()
        object Ignore : Decision()
    }

    /**
     * Exponential backoff for reconnect attempt 1-based: 1s, 2s, 4s, 8s, 16s,
     * then 30s cap. Jitter is applied separately via [reconnectDelayMs].
     */
    fun backoffMs(attempt: Int): Long {
        val n = attempt.coerceAtLeast(1)
        return (BASE_RECONNECT_MS * (1L shl (n - 1).coerceAtMost(5)))
            .coerceAtMost(MAX_RECONNECT_MS)
    }

    /** Upper bound of the additive jitter window (25% of backoff). */
    fun maxJitterMs(attempt: Int): Long = backoffMs(attempt) / 4

    fun reconnectDelayMs(attempt: Int, jitterMs: Long): Long {
        val base = backoffMs(attempt)
        val j = jitterMs.coerceAtLeast(0L)
        return (base + j).coerceAtMost(MAX_RECONNECT_MS)
    }

    fun interpret(text: String, watched: Set<String>): Decision {
        val obj = try {
            JSONObject(text)
        } catch (_: Exception) {
            return Decision.Ignore
        }
        return when (obj.optString("type")) {
            "auth_required" -> Decision.SendAuth
            "auth_ok" -> Decision.Subscribe
            "auth_invalid" -> Decision.AuthInvalid
            "event" -> {
                val ding = DoorbellEventFilter.match(text, watched)
                if (ding != null) Decision.Event(ding) else Decision.Ignore
            }
            else -> Decision.Ignore
        }
    }

    fun authPayload(token: String): String =
        JSONObject()
            .put("type", "auth")
            .put("access_token", token)
            .toString()

    fun subscribePayload(id: Int, eventType: String): String =
        JSONObject()
            .put("id", id)
            .put("type", "subscribe_events")
            .put("event_type", eventType)
            .toString()

    /** True if [message] looks like it contains a raw HA token. */
    @VisibleForTesting
    fun messageLooksLikeSecret(message: String, token: String): Boolean {
        if (token.isBlank()) return false
        return message.contains(token)
    }
}
