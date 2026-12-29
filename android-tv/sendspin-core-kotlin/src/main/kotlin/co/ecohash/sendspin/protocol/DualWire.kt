package co.ecohash.sendspin.protocol

/**
 * Dual-wire decode helpers for Sendspin Protocol 1.0 Phase A.
 *
 * aiosendspin 9.1.1 still emits the historical names (`static_delay_ms`,
 * `set_static_delay`); the spec has already renamed them (`output_delay_ms`,
 * `set_output_delay`). Consumers encode the names 9.1.1 parses and decode
 * both. JSON-null is a present Map value of `null` and is skipped so the
 * other key can win.
 */
object DualWire {
    fun intPref(objKeys: Map<String, Any?>, newKey: String, oldKey: String): Int? {
        fun asInt(v: Any?): Int? = when (v) {
            null -> null
            is Number -> v.toInt()
            is String -> v.toIntOrNull()
            else -> null
        }
        return asInt(objKeys[newKey]) ?: asInt(objKeys[oldKey])
    }
    fun isSetDelay(command: String): Boolean =
        command == "set_output_delay" || command == "set_static_delay"
}
