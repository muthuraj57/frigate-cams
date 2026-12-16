package com.muthuraj.cams.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StoreTest {
    @Test
    fun launchStrikes_oneStrikePerLaunch_triggerOnTheThirdLaunch() {
        var saved = 0
        fun launch() = LaunchStrikes(3, load = { saved }, save = { saved = it })
        val first = launch()
        repeat(10) { assertFalse(first.fail(), "many failures in one launch = one strike") }
        assertEquals(1, saved)
        val second = launch()
        assertFalse(second.fail())
        assertEquals(2, saved)
        val third = launch()
        assertTrue(third.fail(), "failures on 3 separate launches")
        assertEquals(0, saved, "starts over")
        assertFalse(third.fail())

        // a success ends the streak
        val a = launch(); a.fail()
        val b = launch(); b.fail()
        assertEquals(2, saved)
        val c = launch(); c.succeed()
        assertEquals(0, saved)
        assertFalse(c.fail(), "a failure after the success is a new streak")
        assertEquals(1, saved)
    }

    /** Records the order of store writes. */
    private class LoggingStore : SecureStore {
        val map = mutableMapOf<String, String>()
        val log = mutableListOf<String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { log += "put $key"; map[key] = value }
        override fun remove(key: String) { log += "remove $key"; map.remove(key) }
    }

    @Test
    fun session_diskMatchesStateAfterEachChange() {
        val store = LoggingStore()
        val session = SessionStore(store)
        session.signIn(Credentials("u", "p"), "T1")
        val gen = session.generation
        assertTrue(session.updateTokenIf(gen, "T2"))
        assertEquals("T2", store.map["frigate_token"])
        session.clear()
        assertTrue(store.map.isEmpty())
        assertFalse(session.updateTokenIf(gen, "LATE"), "token after logout is dropped")
        assertNull(store.map["frigate_token"])
        assertNull(SessionStore(store).credentials.value)
        assertEquals(
            listOf(
                "put frigate_user", "put frigate_password", "put frigate_token", "put frigate_token",
                "remove frigate_token", "remove frigate_user", "remove frigate_password",
            ),
            store.log,
        )
    }
}
