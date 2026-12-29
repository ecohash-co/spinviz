package co.ecohash.sendspin.noise

/**
 * Post-handshake framing matching aiosendspin 9.1.1 `EncryptedWebSocket`:
 * type 0 = JSON body, types 2/3 = fragment more/end.
 */
class NoiseTransport(
    private val session: NoiseKKpsk2,
    private val maxReassembled: Int = MAX_REASSEMBLED
) {
    private var reasmBuf: ByteArray? = null
    private var reasmType: Int? = null

    fun encryptJson(json: String): ByteArray {
        val plaintext = byteArrayOf(NoiseConstants.MSG_TYPE_JSON_BODY.toByte()) +
            json.toByteArray(Charsets.UTF_8)
        return encryptPlaintext(plaintext)
    }

    /** [typed] already has the role type byte (e.g. 4 for audio). */
    fun encryptTyped(typed: ByteArray): ByteArray {
        require(typed.isNotEmpty()) { "binary payload must include a leading type byte" }
        return encryptPlaintext(typed)
    }

    /**
     * Decrypt one WebSocket binary frame. Returns null if this was a non-final
     * fragment (caller should wait). JSON bodies are returned as [Decrypted.Json].
     */
    fun decryptFrame(ciphertext: ByteArray): Decrypted? {
        val plaintext = session.decrypt(ciphertext)
        if (plaintext.isEmpty()) throw NoiseAuthException("empty plaintext after Noise decrypt")
        val type = plaintext[0].toInt() and 0xff
        return when (type) {
            NoiseConstants.MSG_TYPE_FRAGMENT_MORE -> {
                onFragmentMore(plaintext)
                null
            }
            NoiseConstants.MSG_TYPE_FRAGMENT_END -> onFragmentEnd(plaintext)
            else -> {
                if (reasmBuf != null) {
                    throw NoiseAuthException("non-fragment frame while a fragmented message is in flight")
                }
                dispatch(plaintext)
            }
        }
    }

    sealed class Decrypted {
        data class Json(val text: String) : Decrypted()
        data class Binary(val data: ByteArray) : Decrypted() {
            override fun equals(other: Any?): Boolean =
                other is Binary && data.contentEquals(other.data)
            override fun hashCode(): Int = data.contentHashCode()
        }
    }

    private fun encryptPlaintext(plaintext: ByteArray): ByteArray {
        if (plaintext.size <= NoiseConstants.MAX_TRANSPORT_PLAINTEXT) {
            return session.encrypt(plaintext)
        }
        // Callers that need multi-frame artwork should use [fragment].
        // Keep a single-frame encrypt for the common path; oversized payloads
        // are split here into one ciphertext per fragment frame — the sender
        // must write each returned frame as its own WebSocket binary message.
        error("plaintext ${plaintext.size} exceeds one Noise frame; use fragment()")
    }

    fun fragmentAndEncrypt(plaintext: ByteArray): List<ByteArray> {
        if (plaintext.size <= NoiseConstants.MAX_TRANSPORT_PLAINTEXT) {
            return listOf(session.encrypt(plaintext))
        }
        return fragment(plaintext).map { session.encrypt(it) }
    }

    private fun onFragmentMore(plaintext: ByteArray) {
        if (reasmBuf == null) {
            if (plaintext.size < 2) throw NoiseAuthException("fragment-more start missing orig_type")
            reasmType = plaintext[1].toInt() and 0xff
            val first = plaintext.copyOfRange(2, plaintext.size)
            if (first.size > maxReassembled) {
                throw NoiseAuthException("fragmented message exceeds maximum reassembly size")
            }
            reasmBuf = first
        } else {
            val data = plaintext.copyOfRange(1, plaintext.size)
            val nextLen = (reasmBuf?.size ?: 0) + data.size
            if (nextLen > maxReassembled) {
                reasmBuf = null
                reasmType = null
                throw NoiseAuthException("fragmented message exceeds maximum reassembly size")
            }
            reasmBuf = (reasmBuf ?: ByteArray(0)) + data
        }
    }

    private fun onFragmentEnd(plaintext: ByteArray): Decrypted {
        val buf = reasmBuf
        val orig = reasmType
        if (buf == null || orig == null) {
            throw NoiseAuthException("fragment-end with no message in flight")
        }
        val data = plaintext.copyOfRange(1, plaintext.size)
        if (buf.size + data.size > maxReassembled) {
            reasmBuf = null
            reasmType = null
            throw NoiseAuthException("fragmented message exceeds maximum reassembly size")
        }
        val reassembled = byteArrayOf(orig.toByte()) + buf + data
        reasmBuf = null
        reasmType = null
        return dispatch(reassembled)
    }

    private fun dispatch(plaintext: ByteArray): Decrypted {
        val type = plaintext[0].toInt() and 0xff
        return if (type == NoiseConstants.MSG_TYPE_JSON_BODY) {
            Decrypted.Json(String(plaintext, 1, plaintext.size - 1, Charsets.UTF_8))
        } else {
            Decrypted.Binary(plaintext)
        }
    }

    companion object {
        const val MAX_REASSEMBLED = 64 * 1024 * 1024

        internal fun fragment(plaintext: ByteArray): List<ByteArray> {
            val origType = plaintext[0]
            val data = plaintext.copyOfRange(1, plaintext.size)
            val firstCap = NoiseConstants.MAX_TRANSPORT_PLAINTEXT - 2
            val contCap = NoiseConstants.MAX_TRANSPORT_PLAINTEXT - 1
            val frames = mutableListOf<ByteArray>()
            val firstLen = minOf(firstCap, data.size)
            frames += byteArrayOf(NoiseConstants.MSG_TYPE_FRAGMENT_MORE.toByte(), origType) +
                data.copyOfRange(0, firstLen)
            var offset = firstLen
            while (offset < data.size) {
                val remaining = data.size - offset
                val last = remaining <= contCap
                val take = minOf(contCap, remaining)
                val tag = if (last) {
                    NoiseConstants.MSG_TYPE_FRAGMENT_END
                } else {
                    NoiseConstants.MSG_TYPE_FRAGMENT_MORE
                }
                frames += byteArrayOf(tag.toByte()) + data.copyOfRange(offset, offset + take)
                offset += take
            }
            return frames
        }
    }
}
