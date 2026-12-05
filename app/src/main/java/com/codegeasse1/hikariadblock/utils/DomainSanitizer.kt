package com.codegeasse1.hikariadblock.utils

/**
 * Normalizes user-entered domains, URLs, and hosts into a canonical lowercase
 * domain (or wildcard domain like `*.example.com`) suitable for DNS/proxy matching.
 */
object DomainSanitizer {

    private val VALID_HOST_REGEX = Regex(
        "^(\\*\\.)?[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$"
    )

    /**
     * Extract a clean lowercase domain from raw user input such as:
     * - `example.com`
     * - `https://www.example.com/path?x=1#frag`
     * - `http://user@example.com:8443/foo`
     * - `||example.com^` or `@@||example.com^`
     * - `*.example.com.`
     *
     * Returns empty string if the input cannot yield a valid domain/host.
     */
    fun sanitizeDomain(raw: String): String {
        var s = raw.trim().lowercase()
        if (s.isEmpty()) return ""

        // Strip Adblock rule wrappers if pasted directly
        if (s.startsWith("@@||")) s = s.removePrefix("@@||")
        else if (s.startsWith("@@")) s = s.removePrefix("@@")
        if (s.startsWith("||")) s = s.removePrefix("||")
        if (s.endsWith("^")) s = s.removeSuffix("^")

        // Strip URI scheme
        val schemeIdx = s.indexOf("://")
        if (schemeIdx >= 0) {
            s = s.substring(schemeIdx + 3)
        }

        // Strip userinfo (user:pass@host)
        val atIdx = s.lastIndexOf('@')
        if (atIdx >= 0) {
            s = s.substring(atIdx + 1)
        }

        // Strip path / query / fragment
        val cutIdx = s.indexOfAny(charArrayOf('/', '?', '#'))
        if (cutIdx >= 0) {
            s = s.substring(0, cutIdx)
        }

        // Strip IPv6 brackets or trailing :port
        if (s.startsWith("[")) {
            val closeBracket = s.indexOf(']')
            if (closeBracket > 1) {
                s = s.substring(1, closeBracket)
            }
        } else {
            val colonIdx = s.indexOf(':')
            if (colonIdx > 0) {
                s = s.substring(0, colonIdx)
            }
        }

        // Strip trailing dots
        s = s.trimEnd('.')
        if (s.isEmpty() || s.contains("..")) return ""

        return if (VALID_HOST_REGEX.matches(s)) s else ""
    }
}
