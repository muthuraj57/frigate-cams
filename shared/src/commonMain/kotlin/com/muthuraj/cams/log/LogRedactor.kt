package com.muthuraj.cams.log

/**
 * Removes secrets from a log line before it is stored or shared:
 * - literal [secrets] (the secret header's name and value, the session token, the password),
 *   when at least [MIN_SECRET_LEN] characters long;
 * - JWTs (Frigate's `frigate_token` is one);
 * - `Bearer <x>`, and the values of Cookie / Set-Cookie / Authorization headers;
 * - values of sensitive URL query / form parameters (`token=`, `password=`, `key=`, ...).
 * Everything else (paths, status codes, camera names, timings) is kept.
 */
object LogRedactor {
    const val MASK = "<redacted>"
    private const val MIN_SECRET_LEN = 4

    /** Literal secrets at least this long are matched in any case; shorter ones exactly (no common words masked). */
    private const val CASE_FREE_LEN = 8

    private val jwt = Regex("""eyJ[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]*""")
    private val bearer = Regex("""(?i)\b(bearer)\s+[^\s,;"']+""")
    private val headerValue = Regex("""(?i)\b(cookie|set-cookie|authorization|proxy-authorization)(\s*[:=]\s*)[^\n]*""")
    // JSON-style fields: "password": "x", "token":"x"
    private val jsonField = Regex(
        // unrolled string body (no per-character recursion, ends at the line end). Key-like names
        // only with a secret-ish prefix (api_key, x-api-key, access_key, stream_key, ...), so
        // ordinary fields such as sort_key stay readable.
        """(?i)("(?:(?:[a-z0-9_-]*[_-])?(?:token|password|passwd|secret|apikey|api_key|authorization|cookie|credentials?)|(?:[a-z0-9]+[_-])*(?:api|access|secret|private|auth|session|signing|stream|client|encryption)[_-]key)"\s*:\s*)"[^"\\\n]*(?:\\.[^"\\\n]*)*"""",
    )
    private val queryParam = Regex(
        """(?i)([?&;\s]|^)((?:[a-z0-9_-]*_)?(?:token|access_token|auth|password|passwd|pwd|secret|key|apikey|api_key|sig|signature|session|cookie|credential|credentials))=([^&\s;"'#]+)""",
    )

    /** Only the literal [secrets] (cheap: no regexes), e.g. over a whole export. */
    fun redactLiterals(text: String, secrets: Collection<String>): String {
        var s = text
        // longest first: a secret that contains another is masked whole
        secrets.filter { it.length >= MIN_SECRET_LEN }.sortedByDescending { it.length }.forEach {
            s = s.replace(it, MASK, ignoreCase = it.length >= CASE_FREE_LEN)
        }
        return s
    }

    fun redact(line: String, secrets: Collection<String> = emptyList()): String {
        var s = redactLiterals(line, secrets)
        s = jsonField.replace(s) { "${it.groupValues[1]}\"$MASK\"" }
        s = jwt.replace(s, MASK)
        s = bearer.replace(s) { "${it.groupValues[1]} $MASK" }
        s = headerValue.replace(s) { "${it.groupValues[1]}${it.groupValues[2]}$MASK" }
        s = queryParam.replace(s) { "${it.groupValues[1]}${it.groupValues[2]}=$MASK" }
        return s
    }
}
