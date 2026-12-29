package co.ecohash.sendspin.noise

import java.util.Base64

/** Base64url with no padding — Sendspin peer ids, psk_ids, handshake `data`. */
object Base64Url {
    fun encode(data: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(data)

    fun decode(value: String): ByteArray {
        val pad = (4 - value.length % 4) % 4
        return Base64.getUrlDecoder().decode(value + "=".repeat(pad))
    }
}
