package co.ecohash.sendspin.noise

/**
 * Cleartext handshake JSON. Built with fixed key order so the Noise prologue
 * (concatenation of the exact UTF-8 client/init + server/init bytes) is stable
 * on our side. The server hashes the bytes it *received*, so any valid JSON
 * with the right fields works; we still pin order for tests.
 */
object NoiseHandshakeJson {
    fun clientInit(clientId: String, suite: String = NoiseConstants.SUITE_CHACHA): String =
        """{"payload":{"client_id":"$clientId","version":1,"suite":"$suite"},"type":"client/init"}"""

    fun noiseHandshake(dataB64: String): String =
        """{"payload":{"data":"$dataB64"},"type":"noise/handshake"}"""

    fun msg1Payload(pskId: String): ByteArray =
        """{"psk_id":"$pskId"}""".toByteArray(Charsets.UTF_8)

    fun msg2Payload(): ByteArray = "{}".toByteArray(Charsets.UTF_8)

    fun extractType(json: String): String? {
        val key = "\"type\""
        val i = json.indexOf(key)
        if (i < 0) return null
        val colon = json.indexOf(':', i + key.length)
        val firstQuote = json.indexOf('"', colon + 1)
        val second = json.indexOf('"', firstQuote + 1)
        if (firstQuote < 0 || second < 0) return null
        return json.substring(firstQuote + 1, second)
    }

    fun extractPayloadString(json: String, field: String): String? {
        val key = "\"$field\""
        val i = json.indexOf(key)
        if (i < 0) return null
        val colon = json.indexOf(':', i + key.length)
        val firstQuote = json.indexOf('"', colon + 1)
        val second = json.indexOf('"', firstQuote + 1)
        if (firstQuote < 0 || second < 0) return null
        return json.substring(firstQuote + 1, second)
    }

    fun extractPayloadInt(json: String, field: String): Int? {
        val key = "\"$field\""
        val i = json.indexOf(key)
        if (i < 0) return null
        val colon = json.indexOf(':', i + key.length)
        if (colon < 0) return null
        var p = colon + 1
        while (p < json.length && json[p].isWhitespace()) p++
        val start = p
        while (p < json.length && json[p] in '0'..'9') p++
        if (p == start) return null
        return json.substring(start, p).toInt()
    }
}
