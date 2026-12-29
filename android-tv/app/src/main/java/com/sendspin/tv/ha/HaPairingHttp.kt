package com.sendspin.tv.ha

import java.io.Reader

/**
 * Bounded HTTP/1.0 request-line + header reader for [HaPairingServer].
 * Caps prevent a LAN client from OOM-ing the TV during the pairing window.
 */
internal object HaPairingHttp {
    const val MAX_LINE_LENGTH = 8_192
    const val MAX_HEADER_COUNT = 50

    sealed class ReadLine {
        data class Ok(val line: String) : ReadLine()
        object Eof : ReadLine()
        object TooLong : ReadLine()
    }

    data class ParsedHeaders(
        val contentLength: Int,
        val tooLarge: Boolean,
    )

    fun readLine(reader: Reader, maxLen: Int = MAX_LINE_LENGTH): ReadLine {
        val sb = StringBuilder()
        var sawAny = false
        while (true) {
            val c = reader.read()
            if (c < 0) {
                return if (!sawAny) ReadLine.Eof else ReadLine.Ok(sb.toString())
            }
            sawAny = true
            if (c == '\n'.code) {
                return ReadLine.Ok(sb.toString())
            }
            if (c == '\r'.code) continue
            if (sb.length >= maxLen) {
                drainUntilEol(reader)
                return ReadLine.TooLong
            }
            sb.append(c.toChar())
        }
    }

    fun drainHeaders(reader: Reader, maxCount: Int = MAX_HEADER_COUNT): ParsedHeaders {
        var contentLength = 0
        var count = 0
        while (true) {
            when (val line = readLine(reader)) {
                ReadLine.Eof -> return ParsedHeaders(contentLength, tooLarge = false)
                ReadLine.TooLong -> return ParsedHeaders(0, tooLarge = true)
                is ReadLine.Ok -> {
                    if (line.line.isEmpty()) return ParsedHeaders(contentLength, tooLarge = false)
                    count++
                    if (count > maxCount) return ParsedHeaders(0, tooLarge = true)
                    if (line.line.startsWith("Content-Length:", ignoreCase = true)) {
                        val n = line.line.substringAfter(':').trim().toIntOrNull() ?: 0
                        contentLength = n.coerceAtLeast(0)
                    }
                }
            }
        }
    }

    /**
     * Pairing form. [prefillCode] is whatever the client already sent in `?code=`;
     * the session code is never interpolated into this template.
     */
    fun pairHtml(prefillCode: String, remainingSeconds: Long): String {
        return """
            <!DOCTYPE html><html><head><meta charset="utf-8"/>
            <meta name="viewport" content="width=device-width,initial-scale=1"/>
            <title>SpinViz HA Pairing</title>
            <style>
              body{font-family:system-ui,sans-serif;background:#0b0e14;color:#e8eaed;margin:0;padding:24px}
              .card{max-width:420px;margin:40px auto;background:#161b22;padding:24px;border-radius:16px}
              h1{font-size:1.4rem;margin:0 0 8px}
              p{opacity:.8;line-height:1.4}
              label{display:block;margin:16px 0 6px;font-size:.9rem;opacity:.7}
              input{width:100%;box-sizing:border-box;padding:12px;border-radius:8px;border:1px solid #30363d;background:#0d1117;color:#fff;font-size:1rem}
              button{margin-top:20px;width:100%;padding:14px;border:0;border-radius:10px;background:#4AE2E2;color:#0b0e14;font-weight:700;font-size:1rem}
              .hint{font-size:.85rem;opacity:.6;margin-top:12px}
            </style></head><body><div class="card">
            <h1>SpinViz ↔ Home Assistant</h1>
            <p>Paste your HA long-lived access token. It is sent only to this TV and stored on-device.</p>
            <p class="hint">Type the code shown on the TV. Expires in ${remainingSeconds}s.</p>
            <form method="POST" action="/pair">
              <label>Pairing code (from TV)</label>
              <input name="code" inputmode="numeric" autocomplete="one-time-code" required value="${escape(prefillCode)}"/>
              <label>Long-lived access token</label>
              <input name="token" type="password" autocomplete="off" required placeholder="eyJ…"/>
              <button type="submit">Save on TV</button>
            </form>
            <p class="hint">Create a token in HA → Profile → Long-Lived Access Tokens.</p>
            </div></body></html>
        """.trimIndent()
    }

    fun resultHtml(ok: Boolean, message: String): String {
        val color = if (ok) "#4AE2E2" else "#f85149"
        return """
            <!DOCTYPE html><html><head><meta charset="utf-8"/>
            <meta name="viewport" content="width=device-width,initial-scale=1"/>
            <title>SpinViz Pairing</title>
            <style>body{font-family:system-ui,sans-serif;background:#0b0e14;color:#e8eaed;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0}
            .card{max-width:400px;padding:28px;background:#161b22;border-radius:16px;text-align:center}
            h1{color:$color;font-size:1.3rem}</style></head>
            <body><div class="card"><h1>${if (ok) "Paired" else "Failed"}</h1><p>${escape(message)}</p></div></body></html>
        """.trimIndent()
    }

    fun escape(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun drainUntilEol(reader: Reader) {
        while (true) {
            val c = reader.read()
            if (c < 0 || c == '\n'.code) return
        }
    }
}
