package com.sendspin.core

import org.json.JSONObject

/**
 * JSONObject glue for DualWire delay dual-decode.
 * Never [JSONObject.optInt] without [JSONObject.isNull]: [JSONObject.has] is
 * true for JSON null, and optInt then returns 0, blocking the old-key fallback.
 */
fun JSONObject.intPref(newKey: String, oldKey: String): Int? {
    fun read(k: String): Int? =
        if (has(k) && !isNull(k)) getInt(k) else null
    return read(newKey) ?: read(oldKey)
}
