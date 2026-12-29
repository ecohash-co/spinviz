package com.sendspin.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Explicit recursive conversion of Kotlin maps/collections into org.json types.
 *
 * Android's bundled org.json does not wrap a Map/Collection passed to
 * JSONObject.put(String, Object): JSONStringer.value() falls through to
 * value.toString(), so a raw Map is emitted as a JSON *string* (e.g.
 * "{locations=[operator]}"). Convert nested values ourselves rather than
 * relying on any org.json type coercion.
 */
internal fun jsonValue(value: Any?): Any? = when (value) {
    null -> null
    is JSONObject, is JSONArray -> value
    is Map<*, *> -> jsonObjectOf(value)
    is Iterable<*> -> jsonArrayOf(value)
    is Array<*> -> jsonArrayOf(value.asList())
    else -> value
}

/** Convert a map (recursively) to a real [JSONObject]. Null entries are dropped. */
internal fun jsonObjectOf(map: Map<*, *>): JSONObject = JSONObject().apply {
    for ((k, v) in map) {
        val converted = jsonValue(v) ?: continue
        put(k.toString(), converted)
    }
}

/** Convert an iterable (recursively) to a real [JSONArray]. */
internal fun jsonArrayOf(items: Iterable<*>): JSONArray = JSONArray().apply {
    for (v in items) put(jsonValue(v) ?: JSONObject.NULL)
}
