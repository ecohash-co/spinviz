package co.ecohash.sendspin.noise

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class NoiseKKpsk2Test {

    @Test
    fun sentinelPskId_matchesPublishedConstant() {
        assertEquals("GFsV9tLaSQm9HcFWpKsgYQOr7wFTvNUtkmFwuVz3zoo", NoiseConstants.SENTINEL_PSK_ID)
        assertEquals(43, NoiseConstants.SENTINEL_PSK_ID.length)
    }

    @Test
    fun identity_peerIdIs43CharBase64url() {
        val id = X25519Identity.generate()
        assertEquals(43, id.peerId.length)
        assertArrayEquals(id.publicBytes, X25519Identity.publicFromPeerId(id.peerId))
        val roundtrip = X25519Identity.fromPrivateB64u(id.privateB64u)
        assertEquals(id.peerId, roundtrip.peerId)
    }

    @Test
    fun handshake_roundTripThenTransport() {
        val client = X25519Identity.generate()
        val server = X25519Identity.generate()
        val clientInit = NoiseHandshakeJson.clientInit(client.peerId)
        val serverInit =
            """{"payload":{"server_id":"${server.peerId}","version":1},"type":"server/init"}"""
        val prologue = clientInit.toByteArray(Charsets.UTF_8) + serverInit.toByteArray(Charsets.UTF_8)
        val psk = NoiseConstants.SENTINEL_PSK

        val rngA = SecureRandom()
        val rngB = SecureRandom()
        val initiator = NoiseKKpsk2.initiator(server, client.publicBytes, prologue, psk, rngA)
        val responder = NoiseKKpsk2.responder(client, server.publicBytes, prologue, random = rngB)

        val msg1 = initiator.writeMessage1(NoiseHandshakeJson.msg1Payload(NoiseConstants.SENTINEL_PSK_ID))
        val inner1 = responder.readMessage1(msg1)
        assertEquals(
            NoiseConstants.SENTINEL_PSK_ID,
            NoiseHandshakeJson.extractPayloadString(String(inner1, Charsets.UTF_8), "psk_id")
        )
        responder.mixPsk(psk)
        val msg2 = responder.writeMessage2(NoiseHandshakeJson.msg2Payload())
        val inner2 = initiator.readMessage2(msg2)
        assertEquals("{}", String(inner2, Charsets.UTF_8))

        assertTrue(initiator.isHandshakeFinished)
        assertTrue(responder.isHandshakeFinished)
        assertArrayEquals(initiator.handshakeHash(), responder.handshakeHash())

        val hello = """{"payload":{"name":"MA"},"type":"server/hello"}"""
        val ct = initiator.encrypt(
            byteArrayOf(NoiseConstants.MSG_TYPE_JSON_BODY.toByte()) + hello.toByteArray()
        )
        val pt = responder.decrypt(ct)
        assertEquals(0, pt[0].toInt())
        assertEquals(hello, String(pt, 1, pt.size - 1, Charsets.UTF_8))

        val reply = """{"payload":{"name":"Kitchen"},"type":"client/hello"}"""
        val ct2 = responder.encrypt(
            byteArrayOf(NoiseConstants.MSG_TYPE_JSON_BODY.toByte()) + reply.toByteArray()
        )
        val pt2 = initiator.decrypt(ct2)
        assertEquals(reply, String(pt2, 1, pt2.size - 1, Charsets.UTF_8))
    }

    @Test
    fun transport_jsonRoundTripViaWrapper() {
        val (init, resp) = finishedPair()
        val send = NoiseTransport(init)
        val recv = NoiseTransport(resp)
        val json = """{"type":"client/time","payload":{"client_transmitted":1}}"""
        val frame = send.encryptJson(json)
        val dec = recv.decryptFrame(frame) as NoiseTransport.Decrypted.Json
        assertEquals(json, dec.text)
    }

    @Test
    fun handshakeJson_extractType() {
        val init = NoiseHandshakeJson.clientInit("abc")
        assertEquals("client/init", NoiseHandshakeJson.extractType(init))
        assertEquals("abc", NoiseHandshakeJson.extractPayloadString(init, "client_id"))
        assertEquals(1, NoiseHandshakeJson.extractPayloadInt(init, "version"))
    }

    @Test
    fun aead_rfc8439Section282() {
        val key = hex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
        val nonce = hex("070000004041424344454647")
        val ad = hex("50515253c0c1c2c3c4c5c6c7")
        val plaintext =
            "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it."
                .toByteArray(Charsets.US_ASCII)
        val expected = hex(
            "d31a8d34648e60db7b86afbc53ef7ec2" +
                "a4aded51296e08fea9e2b5a736ee62d6" +
                "3dbea45e8ca9671282fafb69da92728b" +
                "1a71de0a9e060b2905d6a5b67ecd3b36" +
                "92ddbd7f2d778b8c9803aee328091b58" +
                "fab324e4fad675945585808b4831d7bc" +
                "3ff4def08e4b7a9de576d26586cec64b" +
                "6116" +
                "1ae10b594f09e26a7e902ecbd0600691"
        )
        val sealed = NoiseKKpsk2.aeadSeal(key, nonce, ad, plaintext)
        assertArrayEquals(expected, sealed)
        assertArrayEquals(plaintext, NoiseKKpsk2.aeadOpen(key, nonce, ad, sealed))
    }

    @Test
    fun handshake_prologueMismatchFailsAead() {
        val client = X25519Identity.generate()
        val server = X25519Identity.generate()
        val clientInit = NoiseHandshakeJson.clientInit(client.peerId)
        val serverInit =
            """{"payload":{"server_id":"${server.peerId}","version":1},"type":"server/init"}"""
        val prologue = clientInit.toByteArray(Charsets.UTF_8) + serverInit.toByteArray(Charsets.UTF_8)
        val badPrologue = prologue + byteArrayOf(0x00)
        val psk = NoiseConstants.SENTINEL_PSK
        val initiator = NoiseKKpsk2.initiator(server, client.publicBytes, prologue, psk)
        val responder = NoiseKKpsk2.responder(client, server.publicBytes, badPrologue)
        val msg1 = initiator.writeMessage1(NoiseHandshakeJson.msg1Payload(NoiseConstants.SENTINEL_PSK_ID))
        try {
            responder.readMessage1(msg1)
            throw AssertionError("expected AEAD failure on prologue mismatch")
        } catch (e: NoiseAuthException) {
            assertTrue(e.message!!.contains("AEAD"))
        }
    }

    @Test
    fun handshake_wrongPskFailsMessage2() {
        val (initiator, responder, msg1) = pairBeforeMsg2()
        responder.readMessage1(msg1)
        responder.mixPsk(ByteArray(NoiseConstants.PSK_SIZE) { 0x11 })
        val msg2 = responder.writeMessage2(NoiseHandshakeJson.msg2Payload())
        try {
            initiator.readMessage2(msg2)
            throw AssertionError("expected AEAD failure on PSK mismatch")
        } catch (e: NoiseAuthException) {
            assertTrue(e.message!!.contains("AEAD"))
        }
    }

    @Test
    fun transport_fragmentsReassembleJson() {
        val (init, resp) = finishedPair()
        val send = NoiseTransport(init)
        val recv = NoiseTransport(resp)
        val json = """{"type":"artwork","payload":{"blob":"${"A".repeat(80_000)}"}}"""
        val frames = send.fragmentAndEncrypt(
            byteArrayOf(NoiseConstants.MSG_TYPE_JSON_BODY.toByte()) + json.toByteArray(Charsets.UTF_8)
        )
        assertTrue("expected multiple WS frames, got ${frames.size}", frames.size >= 2)
        var last: NoiseTransport.Decrypted? = null
        for ((i, frame) in frames.withIndex()) {
            val dec = recv.decryptFrame(frame)
            if (i < frames.lastIndex) {
                assertEquals(null, dec)
            } else {
                last = dec
            }
        }
        val got = last as NoiseTransport.Decrypted.Json
        assertEquals(json, got.text)
    }

    @Test
    fun transport_reassemblyCapRejectsOversize() {
        val (init, resp) = finishedPair()
        val recv = NoiseTransport(resp, maxReassembled = 16)
        val more = byteArrayOf(
            NoiseConstants.MSG_TYPE_FRAGMENT_MORE.toByte(),
            NoiseConstants.MSG_TYPE_JSON_BODY.toByte()
        ) + ByteArray(12) { 0x41 }
        val end = byteArrayOf(NoiseConstants.MSG_TYPE_FRAGMENT_END.toByte()) + ByteArray(12) { 0x42 }
        assertEquals(null, recv.decryptFrame(init.encrypt(more)))
        try {
            recv.decryptFrame(init.encrypt(end))
            throw AssertionError("expected reassembly cap")
        } catch (e: NoiseAuthException) {
            assertTrue(e.message!!.contains("reassembly"))
        }
    }

    @Test
    fun transport_manualFragmentsReassemble() {
        val (init, resp) = finishedPair()
        val recv = NoiseTransport(resp)
        val more = byteArrayOf(
            NoiseConstants.MSG_TYPE_FRAGMENT_MORE.toByte(),
            NoiseConstants.MSG_TYPE_JSON_BODY.toByte()
        ) + "{\"x\":".toByteArray(Charsets.UTF_8)
        val end = byteArrayOf(NoiseConstants.MSG_TYPE_FRAGMENT_END.toByte()) +
            "1}".toByteArray(Charsets.UTF_8)
        assertEquals(null, recv.decryptFrame(init.encrypt(more)))
        val dec = recv.decryptFrame(init.encrypt(end)) as NoiseTransport.Decrypted.Json
        assertEquals("{\"x\":1}", dec.text)
    }

    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "")
        require(clean.length % 2 == 0)
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun pairBeforeMsg2(): Triple<NoiseKKpsk2, NoiseKKpsk2, ByteArray> {
        val client = X25519Identity.generate()
        val server = X25519Identity.generate()
        val clientInit = NoiseHandshakeJson.clientInit(client.peerId)
        val serverInit =
            """{"payload":{"server_id":"${server.peerId}","version":1},"type":"server/init"}"""
        val prologue = clientInit.toByteArray(Charsets.UTF_8) + serverInit.toByteArray(Charsets.UTF_8)
        val psk = NoiseConstants.SENTINEL_PSK
        val initiator = NoiseKKpsk2.initiator(server, client.publicBytes, prologue, psk)
        val responder = NoiseKKpsk2.responder(client, server.publicBytes, prologue)
        val msg1 = initiator.writeMessage1(NoiseHandshakeJson.msg1Payload(NoiseConstants.SENTINEL_PSK_ID))
        return Triple(initiator, responder, msg1)
    }

    private fun finishedPair(): Pair<NoiseKKpsk2, NoiseKKpsk2> {
        val client = X25519Identity.generate()
        val server = X25519Identity.generate()
        val clientInit = NoiseHandshakeJson.clientInit(client.peerId)
        val serverInit =
            """{"payload":{"server_id":"${server.peerId}","version":1},"type":"server/init"}"""
        val prologue = clientInit.toByteArray(Charsets.UTF_8) + serverInit.toByteArray(Charsets.UTF_8)
        val psk = NoiseConstants.SENTINEL_PSK
        val initiator = NoiseKKpsk2.initiator(server, client.publicBytes, prologue, psk)
        val responder = NoiseKKpsk2.responder(client, server.publicBytes, prologue)
        val msg1 = initiator.writeMessage1(NoiseHandshakeJson.msg1Payload(NoiseConstants.SENTINEL_PSK_ID))
        responder.readMessage1(msg1)
        responder.mixPsk(psk)
        val msg2 = responder.writeMessage2(NoiseHandshakeJson.msg2Payload())
        initiator.readMessage2(msg2)
        return initiator to responder
    }
}
