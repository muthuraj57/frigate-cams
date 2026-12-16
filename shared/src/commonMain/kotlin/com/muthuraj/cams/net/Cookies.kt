package com.muthuraj.cams.net

/**
 * Pulls a cookie value out of Set-Cookie header values. Handles one header per cookie
 * (OkHttp) and the comma-joined form NSHTTPURLResponse produces for several cookies
 * (where `Expires=Wed, 21 Oct ...` also contains commas). An empty value (a logout that
 * clears the cookie) returns null. The last occurrence wins.
 */
object Cookies {
    const val FRIGATE_TOKEN = "frigate_token"

    fun extract(setCookieHeaders: List<String>, name: String = FRIGATE_TOKEN): String? {
        val regex = Regex("""(?:^|[,;])\s*${Regex.escape(name)}=([^;,\s]*)""")
        var found: String? = null
        for (header in setCookieHeaders) {
            for (m in regex.findAll(header)) {
                found = m.groupValues[1]
            }
        }
        return found?.trim('"')?.takeIf { it.isNotEmpty() }
    }

    fun header(token: String): String = "$FRIGATE_TOKEN=$token"
}
