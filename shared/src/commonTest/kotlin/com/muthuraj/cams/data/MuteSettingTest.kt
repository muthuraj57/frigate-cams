package com.muthuraj.cams.data

import com.russhwolf.settings.MapSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MuteSettingTest {
    private val defaults = ConfigDefaults(lanUrl = "", remoteUrl = "", headerName = "", headerValue = "", cameras = emptyList())

    @Test
    fun mutedByDefault() {
        assertTrue(AppSettings(MapSettings(), defaults).muted.value)
    }

    @Test
    fun toggleIsPersistedAcrossInstances() {
        val store = MapSettings()
        val first = AppSettings(store, defaults)
        first.setMuted(false)
        assertFalse(first.muted.value)
        // a new launch reads the saved value
        assertFalse(AppSettings(store, defaults).muted.value)
        first.setMuted(true)
        assertTrue(AppSettings(store, defaults).muted.value)
        assertEquals(true, store.getBooleanOrNull("muted"))
    }
}
