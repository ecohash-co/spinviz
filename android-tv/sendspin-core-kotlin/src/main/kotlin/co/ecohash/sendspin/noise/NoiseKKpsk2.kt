package co.ecohash.sendspin.noise

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.engines.ChaCha7539Engine
import org.bouncycastle.crypto.macs.Poly1305
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Noise_KKpsk2_25519_ChaChaPoly_SHA256 as used by aiosendspin 9.1.1.
 *
 * The Sendspin **server is the Noise initiator** even when it dialed our
 * WebSocket. the companion app is always the responder.
 *
 * KKpsk2: pre-messages `-> s, <- s`; message 1 `e, es, ss`; message 2
 * `e, ee, se, psk`. The PSK is mixed at the end of message 2, so the
 * responder can delay [mixPsk] until after decrypting message 1's `psk_id`.
 */
class NoiseKKpsk2 private constructor(
    private val initiator: Boolean,
    localStatic: X25519Identity,
    remoteStaticPub: ByteArray,
    prologue: ByteArray,
    psk: ByteArray,
    private val random: SecureRandom
) {
    private val localPriv: X25519PrivateKeyParameters = localStatic.privateParams()
    private val localPub: ByteArray = localStatic.publicBytes
    private val remoteStatic: ByteArray = remoteStaticPub.copyOf()

    private var ck: ByteArray
    private var h: ByteArray
    private var k: ByteArray? = null
    private var n: Long = 0

    private var localEphemeral: X25519PrivateKeyParameters? = null
    private var localEphemeralPub: ByteArray? = null
    private var remoteEphemeral: ByteArray? = null

    private var handshakePsk: ByteArray = psk.copyOf()
    private var handshakeFinished = false
    private var handshakeHash: ByteArray? = null

    private var sendCipher: CipherState? = null
    private var recvCipher: CipherState? = null

    init {
        require(remoteStaticPub.size == NoiseConstants.KEY_SIZE)
        require(psk.size == NoiseConstants.PSK_SIZE)
        val name = NoiseConstants.PROTOCOL_NAME.toByteArray(Charsets.US_ASCII)
        h = sha256(name)
        ck = h.copyOf()
        mixHash(prologue)
        // Pre-messages: initiator s, then responder s (same order on both sides).
        if (initiator) {
            mixHash(localPub)
            mixHash(remoteStatic)
        } else {
            mixHash(remoteStatic)
            mixHash(localPub)
        }
    }

    fun mixPsk(psk: ByteArray) {
        require(psk.size == NoiseConstants.PSK_SIZE)
        handshakePsk = psk.copyOf()
    }

    /** Initiator: write message 1. Payload is typically JSON `{"psk_id":...}`. */
    fun writeMessage1(payload: ByteArray): ByteArray {
        check(initiator && !handshakeFinished)
        val e = X25519PrivateKeyParameters(random)
        localEphemeral = e
        localEphemeralPub = e.generatePublicKey().encoded
        mixHash(localEphemeralPub!!)
        // Noise PSK patterns: MixKey(e.public) immediately after MixHash(e.public).
        mixKey(localEphemeralPub!!)
        mixKey(dh(e, remoteStatic))
        mixKey(dh(localPriv, remoteStatic))
        val encrypted = encryptAndHash(payload)
        return localEphemeralPub!! + encrypted
    }

    /** Responder: read message 1; returns the decrypted payload (`psk_id` JSON). */
    fun readMessage1(message: ByteArray): ByteArray {
        check(!initiator && !handshakeFinished)
        require(message.size >= NoiseConstants.KEY_SIZE)
        val re = message.copyOfRange(0, NoiseConstants.KEY_SIZE)
        remoteEphemeral = re
        mixHash(re)
        mixKey(re)
        mixKey(dh(localPriv, re))
        mixKey(dh(localPriv, remoteStatic))
        return decryptAndHash(message.copyOfRange(NoiseConstants.KEY_SIZE, message.size))
    }

    /** Responder: write message 2. Payload is typically `{}`. Call [mixPsk] first. */
    fun writeMessage2(payload: ByteArray): ByteArray {
        check(!initiator && !handshakeFinished)
        val e = X25519PrivateKeyParameters(random)
        localEphemeral = e
        localEphemeralPub = e.generatePublicKey().encoded
        val re = remoteEphemeral ?: error("readMessage1 first")
        mixHash(localEphemeralPub!!)
        mixKey(localEphemeralPub!!)
        mixKey(dh(e, re))
        mixKey(dh(e, remoteStatic)) // se: responder e × initiator s
        mixKeyAndHash(handshakePsk)
        val encrypted = encryptAndHash(payload)
        split()
        return localEphemeralPub!! + encrypted
    }

    /** Initiator: read message 2. */
    fun readMessage2(message: ByteArray): ByteArray {
        check(initiator && !handshakeFinished)
        require(message.size >= NoiseConstants.KEY_SIZE)
        val re = message.copyOfRange(0, NoiseConstants.KEY_SIZE)
        remoteEphemeral = re
        val e = localEphemeral ?: error("writeMessage1 first")
        mixHash(re)
        mixKey(re)
        mixKey(dh(e, re))
        mixKey(dh(localPriv, re)) // se: initiator s × responder e
        mixKeyAndHash(handshakePsk)
        val payload = decryptAndHash(message.copyOfRange(NoiseConstants.KEY_SIZE, message.size))
        split()
        return payload
    }

    val isHandshakeFinished: Boolean get() = handshakeFinished

    fun handshakeHash(): ByteArray =
        handshakeHash?.copyOf() ?: error("handshake not finished")

    fun encrypt(plaintext: ByteArray): ByteArray {
        val c = sendCipher ?: error("handshake not finished")
        return c.encrypt(ByteArray(0), plaintext)
    }

    fun decrypt(ciphertext: ByteArray): ByteArray {
        val c = recvCipher ?: error("handshake not finished")
        return c.decrypt(ByteArray(0), ciphertext)
    }

    private fun split() {
        val (k1, k2) = hkdf(ck, ByteArray(0), 2)
        handshakeHash = h.copyOf()
        handshakeFinished = true
        if (initiator) {
            sendCipher = CipherState(k1)
            recvCipher = CipherState(k2)
        } else {
            sendCipher = CipherState(k2)
            recvCipher = CipherState(k1)
        }
        k = null
    }

    private fun mixHash(data: ByteArray) {
        h = sha256(h + data)
    }

    private fun mixKey(ikm: ByteArray) {
        val (newCk, newK) = hkdf(ck, ikm, 2)
        ck = newCk
        k = newK
        n = 0
    }

    private fun mixKeyAndHash(ikm: ByteArray) {
        val parts = hkdf(ck, ikm, 3)
        ck = parts[0]
        mixHash(parts[1])
        k = parts[2]
        n = 0
    }

    private fun encryptAndHash(plaintext: ByteArray): ByteArray {
        val key = k
        val ciphertext = if (key == null) {
            plaintext
        } else {
            aeadEncrypt(key, n, h, plaintext).also { n++ }
        }
        mixHash(ciphertext)
        return ciphertext
    }

    private fun decryptAndHash(ciphertext: ByteArray): ByteArray {
        val key = k
        val plaintext = if (key == null) {
            ciphertext
        } else {
            aeadDecrypt(key, n, h, ciphertext).also { n++ }
        }
        mixHash(ciphertext)
        return plaintext
    }

    companion object {
        fun initiator(
            local: X25519Identity,
            remoteStaticPub: ByteArray,
            prologue: ByteArray,
            psk: ByteArray,
            random: SecureRandom = SecureRandom()
        ): NoiseKKpsk2 = NoiseKKpsk2(true, local, remoteStaticPub, prologue, psk, random)

        fun responder(
            local: X25519Identity,
            remoteStaticPub: ByteArray,
            prologue: ByteArray,
            placeholderPsk: ByteArray = ByteArray(NoiseConstants.PSK_SIZE),
            random: SecureRandom = SecureRandom()
        ): NoiseKKpsk2 = NoiseKKpsk2(false, local, remoteStaticPub, prologue, placeholderPsk, random)

        internal fun dh(priv: X25519PrivateKeyParameters, remotePub: ByteArray): ByteArray {
            val agree = X25519Agreement()
            agree.init(priv)
            val out = ByteArray(NoiseConstants.KEY_SIZE)
            agree.calculateAgreement(X25519PublicKeyParameters(remotePub, 0), out, 0)
            return out
        }

        internal fun sha256(data: ByteArray): ByteArray = NoiseConstants.sha256(data)

        internal fun hmac(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        internal fun hkdf(chainingKey: ByteArray, ikm: ByteArray, outputs: Int): List<ByteArray> {
            val temp = hmac(chainingKey, ikm)
            val o1 = hmac(temp, byteArrayOf(0x01))
            if (outputs == 1) return listOf(o1)
            val o2 = hmac(temp, o1 + byteArrayOf(0x02))
            if (outputs == 2) return listOf(o1, o2)
            val o3 = hmac(temp, o2 + byteArrayOf(0x03))
            return listOf(o1, o2, o3)
        }

        /**
         * AEAD_CHACHA20_POLY1305 (RFC 7539) as Noise specifies: 96-bit nonce is
         * 32 zero bits then little-endian n.
         *
         * Implemented with ChaCha7539 + Poly1305 so we don't depend on a JCA
         * ChaCha20-Poly1305 provider (missing on older Android).
         */
        internal fun aeadEncrypt(key: ByteArray, nonceCounter: Long, ad: ByteArray, plaintext: ByteArray): ByteArray =
            aeadSeal(key, noiseNonce(nonceCounter), ad, plaintext)

        internal fun aeadDecrypt(key: ByteArray, nonceCounter: Long, ad: ByteArray, ciphertextAndTag: ByteArray): ByteArray =
            aeadOpen(key, noiseNonce(nonceCounter), ad, ciphertextAndTag)

        /** RFC 7539 / 8439 AEAD_CHACHA20_POLY1305 with an explicit 96-bit nonce. */
        internal fun aeadSeal(key: ByteArray, nonce12: ByteArray, ad: ByteArray, plaintext: ByteArray): ByteArray {
            require(nonce12.size == 12) { "ChaCha20-Poly1305 nonce must be 12 bytes" }
            val (cipher, macKey) = chacha(key, nonce12)
            val ciphertext = ByteArray(plaintext.size)
            cipher.processBytes(plaintext, 0, plaintext.size, ciphertext, 0)
            val tag = poly1305(macKey, ad, ciphertext)
            return ciphertext + tag
        }

        internal fun aeadOpen(key: ByteArray, nonce12: ByteArray, ad: ByteArray, ciphertextAndTag: ByteArray): ByteArray {
            require(nonce12.size == 12) { "ChaCha20-Poly1305 nonce must be 12 bytes" }
            require(ciphertextAndTag.size >= NoiseConstants.TAG_LEN) { "ciphertext too short" }
            val ct = ciphertextAndTag.copyOfRange(0, ciphertextAndTag.size - NoiseConstants.TAG_LEN)
            val tag = ciphertextAndTag.copyOfRange(ciphertextAndTag.size - NoiseConstants.TAG_LEN, ciphertextAndTag.size)
            val (cipher, macKey) = chacha(key, nonce12)
            val expected = poly1305(macKey, ad, ct)
            if (!constantTimeEquals(expected, tag)) {
                throw NoiseAuthException("AEAD tag mismatch")
            }
            val plaintext = ByteArray(ct.size)
            cipher.processBytes(ct, 0, ct.size, plaintext, 0)
            return plaintext
        }

        private fun noiseNonce(n: Long): ByteArray {
            val nonce = ByteArray(12)
            var v = n
            for (i in 4..11) {
                nonce[i] = (v and 0xff).toByte()
                v = v ushr 8
            }
            return nonce
        }

        private fun chacha(key: ByteArray, nonce: ByteArray): Pair<ChaCha7539Engine, ByteArray> {
            // Stream cipher: always generate keystream with forEncryption=true.
            val engine = ChaCha7539Engine()
            engine.init(true, ParametersWithIV(KeyParameter(key), nonce))
            val polyKeyBlock = ByteArray(64)
            engine.processBytes(polyKeyBlock, 0, 64, polyKeyBlock, 0)
            val macKey = polyKeyBlock.copyOf(32)
            return engine to macKey
        }

        private fun poly1305(macKey: ByteArray, ad: ByteArray, ciphertext: ByteArray): ByteArray {
            val mac = Poly1305()
            mac.init(KeyParameter(macKey))
            mac.update(ad, 0, ad.size)
            val adPad = pad16(ad.size)
            if (adPad > 0) mac.update(ByteArray(adPad), 0, adPad)
            mac.update(ciphertext, 0, ciphertext.size)
            val ctPad = pad16(ciphertext.size)
            if (ctPad > 0) mac.update(ByteArray(ctPad), 0, ctPad)
            val lengths = ByteArray(16)
            writeU64le(lengths, 0, ad.size.toLong())
            writeU64le(lengths, 8, ciphertext.size.toLong())
            mac.update(lengths, 0, 16)
            val tag = ByteArray(16)
            mac.doFinal(tag, 0)
            return tag
        }

        private fun pad16(len: Int): Int = (16 - (len % 16)) % 16

        private fun writeU64le(out: ByteArray, offset: Int, value: Long) {
            var v = value
            for (i in 0..7) {
                out[offset + i] = (v and 0xff).toByte()
                v = v ushr 8
            }
        }

        private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
            if (a.size != b.size) return false
            var d = 0
            for (i in a.indices) d = d or (a[i].toInt() xor b[i].toInt())
            return d == 0
        }
    }

    private class CipherState(key: ByteArray) {
        private val key = key.copyOf()
        private var n: Long = 0
        private val lock = Any()

        fun encrypt(ad: ByteArray, plaintext: ByteArray): ByteArray {
            synchronized(lock) {
                val out = aeadEncrypt(key, n, ad, plaintext)
                n++
                return out
            }
        }

        fun decrypt(ad: ByteArray, ciphertext: ByteArray): ByteArray {
            synchronized(lock) {
                val out = aeadDecrypt(key, n, ad, ciphertext)
                n++
                return out
            }
        }
    }
}

class NoiseAuthException(message: String) : Exception(message)
