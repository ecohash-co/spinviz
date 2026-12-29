package co.ecohash.sendspin.protocol

/**
 * Pure value-level parsing for inbound `server/command` payload fields.
 *
 * The mute flag is the Wave 2 live-bug surface: aiosendspin's
 * PlayerCommandPayload carries the flag under key **`mute`**, while
 * SENDSPIN_VOLUME_PROTOCOL.md documents `muted`. The historical the companion app bug
 * read `args["muted"]` only and defaulted the missing key to true — so every
 * `mute:false` unmute was mis-handled as a mute. Canonical rules:
 *  - read `mute` first, then `muted`;
 *  - tolerate boolean, "true"/"false" string, and 0/1 numeric shapes;
 *  - a PRESENT-but-unparseable or absent value must never silently coerce a
 *    `mute:false` into true.
 *
 * Consumers keep their JSON glue and pass in what they read.
 */
object ServerCommandParse {

    /**
     * Coerce a raw mute value (as pulled out of JSON by the consumer) to a
     * Boolean, or null when the value is absent/unrecognisable. Consumers that
     * treat "no flag" as "leave mute unchanged" (Android TV) act only on
     * non-null; consumers that treat a bare mute command as "mute" (the companion app)
     * use [muteFlag].
     */
    fun coerceMuteValue(raw: Any?): Boolean? = when (raw) {
        is Boolean -> raw
        is String -> !raw.equals("false", ignoreCase = true) && raw.isNotBlank()
        is Number -> raw.toInt() != 0
        else -> null
    }

    /**
     * the companion app-shape parse over a decoded args map: `mute` wins over `muted`,
     * tolerant value coercion, and an absent flag defaults to TRUE (a bare
     * {"command":"mute"} means "mute").
     */
    fun muteFlag(args: Map<String, Any?>?): Boolean {
        val raw = args?.get("mute") ?: args?.get("muted")
        return coerceMuteValue(raw) ?: true
    }
}
