package com.sendspin.visualizer

/**
 * Parser for the "dead preset" exclude list bundled with the app.
 *
 * The vibe-classifier tool (tools/vibe-classifier) captures a thumbnail of
 * every bundled .milk preset and flags the ones that render nothing (near-black
 * output, all-dark palette, or a "completely black screen" VLM description) as
 * dead. It emits `dead_presets.jsonl` — one JSON record per dead preset — where
 * the canonical identity of each preset is the `"id"` field, formatted as
 * `"{category}/{stem}"` (stem = filename without the .milk extension), e.g.
 * `"reaction/goody + geiss  - dead cold"`.
 *
 * We keep the parser pure (no Android / no org.json dependency) so it can be
 * exercised by plain JVM unit tests. It accepts two on-disk formats so a
 * developer can drop either artifact straight into assets:
 *
 *   1. A plain text list — one preset id per line. Blank lines and lines
 *      starting with `#` are ignored. Entries may include or omit the trailing
 *      `.milk` extension.
 *   2. The raw `dead_presets.jsonl` — each line is a JSON object; we pull the
 *      `"id"` value out of each.
 *
 * All ids are normalized to `category/stem` (extension stripped, surrounding
 * whitespace trimmed) so callers can match against extraction-time relative
 * paths regardless of which format shipped.
 */
object PresetExcludeList {

    // Matches  "id" : "<value>"  capturing the (possibly escaped) string body.
    private val ID_REGEX = Regex("\"id\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")

    /** Parse an exclude list from raw lines into a set of normalized ids. */
    fun parse(lines: Sequence<String>): Set<String> {
        val out = HashSet<String>()
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue

            val id = if (line.startsWith("{")) {
                val m = ID_REGEX.find(line) ?: continue
                unescapeJson(m.groupValues[1])
            } else {
                line
            }
            val normalized = normalize(id)
            if (normalized.isNotEmpty()) out.add(normalized)
        }
        return out
    }

    /** Convenience overload for a multi-line blob. */
    fun parse(text: String): Set<String> = parse(text.lineSequence())

    /**
     * Normalize a preset identity to `category/stem`: strip a trailing `.milk`,
     * trim whitespace. The category/stem split itself is preserved verbatim so
     * matching stays exact against the extraction relative path.
     */
    fun normalize(id: String): String {
        val trimmed = id.trim()
        return if (trimmed.endsWith(".milk")) trimmed.dropLast(5) else trimmed
    }

    private fun unescapeJson(s: String): String {
        if (s.indexOf('\\') < 0) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'n' -> sb.append('\n')
                    't' -> sb.append('\t')
                    'r' -> sb.append('\r')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'u' -> {
                        if (i + 5 < s.length) {
                            val hex = s.substring(i + 2, i + 6)
                            val code = hex.toIntOrNull(16)
                            if (code != null) {
                                sb.append(code.toChar())
                                i += 6
                                continue
                            }
                        }
                        sb.append(n)
                    }
                    else -> sb.append(n)
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }
}
