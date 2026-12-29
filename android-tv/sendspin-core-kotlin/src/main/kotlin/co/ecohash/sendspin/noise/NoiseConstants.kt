package co.ecohash.sendspin.noise

import java.security.MessageDigest

object NoiseConstants {
    const val PROTOCOL_VERSION = 1
    const val KEY_SIZE = 32
    const val PSK_SIZE = 32
    const val PEER_ID_SIZE = 43
    const val HASH_LEN = 32
    const val TAG_LEN = 16

    /** Noise 65535-byte transport ceiling minus the 16-byte AEAD tag. */
    const val MAX_TRANSPORT_PLAINTEXT = 65535 - 16

    const val MSG_TYPE_JSON_BODY: Int = 0
    /** aiosendspin 9.1.1 wire (not spec type-1+flags). */
    const val MSG_TYPE_FRAGMENT_MORE: Int = 2
    const val MSG_TYPE_FRAGMENT_END: Int = 3

    const val SUITE_CHACHA = "25519_ChaChaPoly_SHA256"
    const val PROTOCOL_NAME = "Noise_KKpsk2_25519_ChaChaPoly_SHA256"

    val PSK_ID_LABEL: ByteArray = "sendspin-psk-id-v1".toByteArray(Charsets.US_ASCII)
    val SENTINEL_PSK: ByteArray = sha256("sendspin-sentinel-psk-v1".toByteArray(Charsets.US_ASCII))

    /** Published constant: base64url(SHA-256("sendspin-psk-id-v1" || SENTINEL_PSK)). */
    val SENTINEL_PSK_ID: String = pskId(SENTINEL_PSK)

    fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    fun pskId(psk: ByteArray): String {
        require(psk.size == PSK_SIZE) { "PSK must be $PSK_SIZE bytes" }
        return Base64Url.encode(sha256(PSK_ID_LABEL + psk))
    }
}
