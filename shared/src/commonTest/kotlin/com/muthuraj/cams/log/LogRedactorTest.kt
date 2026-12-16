package com.muthuraj.cams.log

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LogRedactorTest {
    private fun r(s: String, secrets: List<String> = emptyList()) = LogRedactor.redact(s, secrets)

    @Test
    fun keepsOrdinaryLines() {
        val line = "vod error camera=cam_a kind=OTHER: ERROR_CODE_TIMEOUT: Player stuck (10000 ms)"
        assertEquals(line, r(line))
        val http = "http GET /api/events?cameras=all&limit=50&before=1700000000.5 -> 200 120ms"
        assertEquals(http, r(http))
    }

    @Test
    fun masksLiteralSecretsLongestFirst() {
        val out = r("header X-Example-Key=abcd1234 and abcd1234xyz", listOf("abcd1234", "abcd1234xyz", "X-Example-Key"))
        assertFalse("abcd1234" in out)
        assertFalse("X-Example-Key" in out)
        assertEquals("header <redacted>=<redacted> and <redacted>", out)
    }

    @Test
    fun ignoresBlankAndTinySecrets() {
        assertEquals("a b c", r("a b c", listOf("", "a", "ab")))
    }

    @Test
    fun masksJwtsAndBearer() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.c2lnbmF0dXJlLXZhbHVl"
        assertEquals("token <redacted>", r("token $jwt"))
        assertEquals("Authorization: <redacted>", r("Authorization: Bearer abc.def"))
        assertEquals("sent bearer <redacted> ok", r("sent bearer abcdef ok"))
    }

    @Test
    fun masksCookieHeaders() {
        assertEquals("Cookie: <redacted>", r("Cookie: frigate_token=xyz; other=1"))
        assertEquals("set-cookie=<redacted>", r("set-cookie=frigate_token=xyz; Path=/"))
    }

    @Test
    fun masksSensitiveQueryValuesOnly() {
        val out = r("GET https://host.example/api/x?camera=a&token=s3cr3t&api_key=k1&frigate_token=t&page=2")
        assertEquals("GET https://host.example/api/x?camera=a&token=<redacted>&api_key=<redacted>&frigate_token=<redacted>&page=2", out)
        assertEquals("login password=<redacted>", r("login password=hunter22"))
        assertTrue(r("/vod/cam/start/1/end/2/master.m3u8").endsWith("master.m3u8"))
    }

    @Test
    fun masksJsonFieldsAndSecretsInAnyCase() {
        assertEquals("""{"user":"viewer","password":"<redacted>"}""", r("""{"user":"viewer","password":"hunter22"}"""))
        assertEquals("""{"access_token": "<redacted>", "n": 1}""", r("""{"access_token": "a\"b", "n": 1}"""))
        assertEquals("<redacted>: v", r("x-example-key: v", listOf("X-Example-Key")))
        assertEquals("<redacted>", r("ABCDEFGH", listOf("abcdefgh")))
        // short secrets only match exactly (a short password must not mask common words)
        assertEquals("Door camera", r("Door camera", listOf("door")))
        assertEquals("<redacted> camera", r("door camera", listOf("door")))
        // plain "key" fields are not secrets
        assertEquals("""{"key":"cam_a"}""", r("""{"key":"cam_a"}"""))
        // but prefixed *_key fields are
        assertEquals("""{"stream_key":"<redacted>","api_access_key": "<redacted>"}""", r("""{"stream_key":"s1","api_access_key": "s2"}"""))
        assertEquals("""{"x-api-key":"<redacted>","apikey":"<redacted>"}""", r("""{"x-api-key":"s3","apikey":"s4"}"""))
        assertEquals("""{"sort_key":"start_time"}""", r("""{"sort_key":"start_time"}"""))
    }

    @Test
    fun literalPassOnly() {
        assertEquals("a <redacted> b token=x", LogRedactor.redactLiterals("a s3cr3t-value b token=x", listOf("s3cr3t-value")))
    }

    @Test
    fun longJsonValueDoesNotOverflow() {
        val long = "x".repeat(300_000)
        assertEquals("""{"token":"<redacted>"}""", r("""{"token":"$long"}"""))
    }
}
