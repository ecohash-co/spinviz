package co.ecohash.sendspin.sync

/**
 * One server/time round-trip observation, all timestamps in µs.
 *
 * [clientTransmitted] MUST be in the client's local MONOTONIC clock domain
 * (System.nanoTime()/1000) — the same domain the receive stamp is read in.
 * [serverReceived]/[serverTransmitted] are in the server's clock domain.
 * Mixing wall-clock send stamps with monotonic receive stamps produces garbage
 * RTT/offset (the historical "silent audio after an NTP step" bug — I-2).
 *
 * Transport-agnostic: consumers map their protocol message type onto this.
 */
data class TimeSample(
    val clientTransmitted: Long,
    val serverReceived: Long,
    val serverTransmitted: Long,
)
