package co.ecohash.sendspin.noise

import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.security.SecureRandom

/**
 * Long-term X25519 identity. [peerId] is the Sendspin `client_id` / `server_id`
 * (43-char base64url public key, no padding).
 */
data class X25519Identity(
    val privateBytes: ByteArray,
    val publicBytes: ByteArray
) {
    init {
        require(privateBytes.size == NoiseConstants.KEY_SIZE)
        require(publicBytes.size == NoiseConstants.KEY_SIZE)
    }

    val peerId: String get() = Base64Url.encode(publicBytes)
    val privateB64u: String get() = Base64Url.encode(privateBytes)

    fun privateParams(): X25519PrivateKeyParameters = X25519PrivateKeyParameters(privateBytes, 0)
    fun publicParams(): X25519PublicKeyParameters = X25519PublicKeyParameters(publicBytes, 0)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is X25519Identity) return false
        return privateBytes.contentEquals(other.privateBytes) &&
            publicBytes.contentEquals(other.publicBytes)
    }

    override fun hashCode(): Int =
        privateBytes.contentHashCode() * 31 + publicBytes.contentHashCode()

    companion object {
        fun generate(random: SecureRandom = SecureRandom()): X25519Identity {
            val priv = X25519PrivateKeyParameters(random)
            val pub = priv.generatePublicKey()
            return X25519Identity(priv.encoded, pub.encoded)
        }

        fun fromPrivateBytes(privateBytes: ByteArray): X25519Identity {
            require(privateBytes.size == NoiseConstants.KEY_SIZE)
            val priv = X25519PrivateKeyParameters(privateBytes, 0)
            return X25519Identity(priv.encoded, priv.generatePublicKey().encoded)
        }

        fun fromPrivateB64u(value: String): X25519Identity =
            fromPrivateBytes(Base64Url.decode(value))

        fun publicFromPeerId(peerId: String): ByteArray {
            require(peerId.length == NoiseConstants.PEER_ID_SIZE) {
                "peer id must be ${NoiseConstants.PEER_ID_SIZE} chars, got ${peerId.length}"
            }
            val pub = Base64Url.decode(peerId)
            require(pub.size == NoiseConstants.KEY_SIZE) { "decoded peer id must be 32 bytes" }
            return pub
        }
    }
}
