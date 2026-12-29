package com.sendspin.tv.ha

import java.net.URI

/**
 * Policy for the doorbell/pairing Home Assistant base URL.
 *
 * HTTPS is allowed anywhere. Cleartext HTTP is allowed only to loopback,
 * RFC1918, and common LAN suffixes (.local / .lan / .internal / .home.arpa).
 * Public cleartext destinations and non-http(s) schemes (file:, javascript:, …)
 * are rejected so the long-lived token is never sent over the open internet
 * in the clear. Android's network-security-config cannot express RFC1918, so
 * this is enforced in code at the URL gate.
 */
object HaBaseUrlPolicy {

    private val PRIVATE_DNS_SUFFIXES = listOf(
        ".local",
        ".lan",
        ".internal",
        ".home.arpa",
        ".localhost",
    )

    fun isAllowed(raw: String): Boolean {
        val uri = parseHttpUri(raw) ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.trim()?.lowercase() ?: return false
        if (host.isEmpty()) return false
        if (scheme == "https") return true
        if (scheme != "http") return false
        return isPrivateLanHost(host)
    }

    internal fun parseHttpUri(raw: String): URI? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val candidate = when {
            trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true) -> trimmed
            hasNonHttpScheme(trimmed) -> return null
            else -> "http://$trimmed"
        }
        return try {
            val uri = URI(candidate)
            if (uri.scheme.equals("http", ignoreCase = true) ||
                uri.scheme.equals("https", ignoreCase = true)
            ) {
                uri
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun isPrivateLanHost(host: String): Boolean {
        val h = host.trim().lowercase().removePrefix("[").removeSuffix("]")
        if (h.isEmpty()) return false
        if (h == "localhost") return true
        if (PRIVATE_DNS_SUFFIXES.any { h.endsWith(it) }) return true
        parseIpv4(h)?.let { return isRfc1918OrLoopback(it) }
        return false
    }

    private fun hasNonHttpScheme(raw: String): Boolean {
        val colon = raw.indexOf(':')
        if (colon <= 0) return false
        val scheme = raw.substring(0, colon)
        if (scheme.equals("http", true) || scheme.equals("https", true)) return false
        // "host:8123" is host:port, not a URI scheme. Schemes are ALPHA *[ALPHA/DIGIT/+/-.]
        // and non-http ones we care about either use "://" or are javascript:/data:/file:.
        val rest = raw.substring(colon + 1)
        val looksLikeScheme = scheme.all { it.isLetter() || it == '+' || it == '-' || it == '.' } &&
            scheme.any { it.isLetter() } &&
            !scheme.contains('.')
        if (!looksLikeScheme) return false
        if (rest.startsWith("//")) return true
        return scheme.equals("javascript", true) ||
            scheme.equals("data", true) ||
            scheme.equals("file", true) ||
            scheme.equals("about", true)
    }

    private fun parseIpv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val nums = IntArray(4)
        for (i in 0..3) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || p.any { !it.isDigit() }) return null
            val n = p.toInt()
            if (n > 255) return null
            nums[i] = n
        }
        return nums
    }

    private fun isRfc1918OrLoopback(octets: IntArray): Boolean {
        val a = octets[0]
        val b = octets[1]
        return when {
            a == 10 -> true
            a == 127 -> true
            a == 192 && b == 168 -> true
            a == 172 && b in 16..31 -> true
            else -> false
        }
    }
}
