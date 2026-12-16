package com.muthuraj.cams.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CookiesTest {
    private val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1In0.c2lnbmF0dXJl"

    @Test
    fun singleHeader() {
        assertEquals(jwt, Cookies.extract(listOf("frigate_token=$jwt; Path=/; HttpOnly; SameSite=lax; Secure")))
    }

    @Test
    fun separateHeaders_picksFrigateToken() {
        val headers = listOf("other=1; Path=/", "frigate_token=$jwt; Path=/")
        assertEquals(jwt, Cookies.extract(headers))
    }

    @Test
    fun darwinCommaJoined_withExpiresComma() {
        val joined = "session=abc; Expires=Wed, 21 Oct 2020 07:28:00 GMT; Path=/, frigate_token=$jwt; Path=/; HttpOnly"
        assertEquals(jwt, Cookies.extract(listOf(joined)))
    }

    @Test
    fun similarNameNotMatched() {
        assertNull(Cookies.extract(listOf("x_frigate_token=nope; Path=/")))
        assertNull(Cookies.extract(listOf("other=1; my_frigate_token=nope")))
    }

    @Test
    fun clearedCookie_isNull() {
        assertNull(Cookies.extract(listOf("frigate_token=; Max-Age=0; Path=/")))
        assertNull(Cookies.extract(listOf("frigate_token=\"\"; Path=/")))
    }

    @Test
    fun quotedValue_unquoted() {
        assertEquals(jwt, Cookies.extract(listOf("frigate_token=\"$jwt\"; Path=/")))
    }

    @Test
    fun lastOccurrenceWins() {
        assertEquals("new", Cookies.extract(listOf("frigate_token=old; Path=/", "frigate_token=new; Path=/")))
    }

    @Test
    fun noHeaders() {
        assertNull(Cookies.extract(emptyList()))
    }
}
