package co.ecohash.sendspin.state

/**
 * Client operational sync state carried at the client/state TOP LEVEL (spec
 * pr-50 / aiosendspin `ClientStateType`). This is the client's SYNC state, NOT
 * the playback/transport state: aiosendspin validates the `state` field against
 * this closed vocabulary and hard-rejects the entire client/state (dropping the
 * connection) on any other value — the I-3 outage class. Playback state
 * (playing/paused) is conveyed via metadata/transport, never here.
 *
 * Wire vocabulary: `synchronized` | `buffering` | `error`.
 *
 * NOTE: [SYNCHRONIZED] and [ERROR] are the only two values the
 * [UnderrunStateMachine] ever emits and the two verified-safe against the live
 * server (MA aiosendspin 6.0.5) + both Kotlin clients. [BUFFERING] exists only
 * to complete the sync-state vocabulary the spec describes; it is NOT emitted
 * by the underrun path (never send an unverified value on the client/state
 * `state` field — that is exactly what re-triggered the hello/state rejection
 * outage).
 */
enum class ClientSyncState(val wire: String) {
    SYNCHRONIZED("synchronized"),
    BUFFERING("buffering"),
    ERROR("error")
}
