package co.ecohash.sendspin.noise

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Conformance gate for [NoiseKKpsk2]: reproduce every byte of the shared
 * reference transcripts.
 *
 * The transcripts are generated from `noiseprotocol` (the library `aiosendspin`,
 * the reference server, uses) and never from this code, so a pass means this
 * implementation and the reference server agree — not that it agrees with itself.
 *
 * Message 2 is the strong assertion: it is a function of the prologue order, the
 * PSK slot, the token list and the mixing order. Any of those being wrong changes
 * the bytes.
 */
class NoiseVectorConformanceTest {

    private val vectors = org.json.JSONObject(
        javaClass.classLoader.getResource("kkpsk2.json")!!.readText(),
    )

    private fun hex(s: String) = ByteArray(s.length / 2) { i ->
        ((Character.digit(s[i * 2], 16) shl 4) or Character.digit(s[i * 2 + 1], 16)).toByte()
    }

    private fun toHex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** A SecureRandom that yields one fixed scalar, then behaves normally. */
    private class FixedScalar(private val scalar: ByteArray) : java.security.SecureRandom() {
        private var used = false
        override fun nextBytes(bytes: ByteArray) {
            if (!used && bytes.size == NoiseConstants.KEY_SIZE) {
                scalar.copyInto(bytes)
                used = true
            } else {
                super.nextBytes(bytes)
            }
        }
    }

    @Test
    fun sentinelPskIdMatchesTheSpecFormula() {
        val sentinel = vectors.getJSONObject("sentinel")
        assertEquals(sentinel.getString("psk_hex"), toHex(NoiseConstants.SENTINEL_PSK))
        assertEquals(sentinel.getString("psk_id_b64url"), NoiseConstants.SENTINEL_PSK_ID)
    }

    @Test
    fun everyExchangeReproducesMessage2AndTransport() {
        val handshakes = vectors.getJSONArray("handshakes")
        var checked = 0
        for (i in 0 until handshakes.length()) {
            val v = handshakes.getJSONObject(i)
            if (v.getString("suite") != NoiseConstants.SUITE_CHACHA) continue
            checked++
            verify(v)
        }
        assertEquals("expected at least one ChaChaPoly exchange", 2, checked)
    }

    private fun verify(v: org.json.JSONObject) {
        val name = v.getString("name")
        val keys = v.getJSONObject("keys")
        val wire = v.getJSONObject("wire")
        val expected = v.getJSONObject("expected")

        val session = NoiseKKpsk2.responder(
            local = X25519Identity.fromPrivateBytes(hex(keys.getString("client_static_priv_hex"))),
            remoteStaticPub = Base64Url.decode(keys.getString("server_static_pub")),
            prologue = hex(wire.getString("prologue_hex")),
            placeholderPsk = ByteArray(NoiseConstants.PSK_SIZE),
            random = FixedScalar(hex(keys.getString("client_ephemeral_priv_hex"))),
        )

        session.readMessage1(hex(wire.getString("msg1_hex")))
        session.mixPsk(hex(v.getString("psk_hex")))

        assertEquals(
            "$name: message 2",
            wire.getString("msg2_hex"),
            toHex(session.writeMessage2(ByteArray(0))),
        )
        assertEquals(
            "$name: handshake hash",
            expected.getString("handshake_hash_hex"),
            toHex(session.handshakeHash()),
        )

        // We are the responder, so we decrypt server->client.
        val s2c = expected.getJSONObject("transport").getJSONObject("server_to_client")
        assertEquals(
            "$name: decrypt server->client",
            s2c.getString("plaintext_hex"),
            toHex(session.decrypt(hex(s2c.getString("ciphertext_hex")))),
        )
    }
}
