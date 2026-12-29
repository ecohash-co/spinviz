package com.sendspin.tv.doorbell

/**
 * A ding (or equivalent) that should surface the doorbell overlay.
 *
 * [entityId] is the HA entity that fired; [cameraEntityHint] may come from a
 * richer Frigate payload later (null for binary_sensor state_changed).
 */
data class DoorbellEvent(
    val entityId: String,
    val newState: String,
    val titleHint: String? = null,
    val cameraEntityHint: String? = null,
    val source: Source = Source.STATE_CHANGED,
) {
    enum class Source { STATE_CHANGED, FRIGATE, OTHER }
}
