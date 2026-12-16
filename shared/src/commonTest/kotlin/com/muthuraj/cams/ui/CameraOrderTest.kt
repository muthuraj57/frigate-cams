package com.muthuraj.cams.ui

import com.muthuraj.cams.ui.home.orderCameras
import com.muthuraj.cams.ui.settings.ServerSettingsViewModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CameraOrderTest {
    @Test
    fun configuredOrderFirst_thenOthers_hiddenDropped() {
        assertEquals(
            listOf("c", "a", "b", "d"),
            orderCameras(configured = listOf("c", "x", "a"), available = listOf("a", "b", "c", "d")),
        )
    }

    @Test
    fun nothingFromServer_usesConfigured() {
        assertEquals(listOf("a", "b"), orderCameras(listOf("a", "b"), emptyList()))
    }

    @Test
    fun nothingConfigured_usesServerOrder() {
        assertEquals(listOf("b", "a"), orderCameras(emptyList(), listOf("b", "a")))
    }

    @Test
    fun urlValidation() {
        val v = ServerSettingsViewModel.Companion
        assertNotNull(v.validate("", "", "", ""))
        assertNotNull(v.validate("https://r.test", "10.0.0.2:8971", "", ""))
        assertNull(v.validate("https://r.test", "", "", ""))
        assertNull(v.validate("", "https://10.0.0.2:8971", "", ""))
        // header: a token name, a value without line breaks
        assertNull(v.validate("https://r.test", "", "X-Access-Key", "abc"))
        assertNotNull(v.validate("https://r.test", "", "X Access", "abc"))
        assertNotNull(v.validate("https://r.test", "", "X-Access-Key", ""))
        assertNotNull(v.validate("https://r.test", "", "X-Access-Key", "a\nb"))
        assertNotNull(v.validate("https://r.test", "", "Cookie", "abc"), "reserved header")
        assertNotNull(v.validate("https://r.test", "", "x-access-key", "caf\u00e9"), "non-ASCII value")
        assertNull(v.validate("https://r.test", "", "X-Access-Key", "a b\tc"))
        // base URLs only; LAN and remote on different hosts
        assertNotNull(v.validate("https://r.test/?a=1", "", "", ""))
        assertNotNull(v.validate("https://r.test/#x", "", "", ""))
        assertNotNull(v.validate("https://u:p@r.test", "", "", ""))
        assertNotNull(v.validate("https://r.test", "http://R.test:8972", "", ""))
        // clearing: only in a generic build
        assertNull(v.validate("", "", "", "", allowEmpty = true))
        assertNotNull(v.validate("", "", "", ""))
    }

    @Test
    fun addressChange_isSchemeHostOrPort() {
        val v = ServerSettingsViewModel.Companion
        val a = com.muthuraj.cams.data.ServerConfig("https://r.test", "http://l.test:8972", "X", "1")
        assertFalse(v.addressChanged(a, a.copy(headerName = "Y", headerValue = "2")), "header only")
        assertFalse(v.addressChanged(a, a.copy(remoteUrl = "https://R.test:443/")), "same origin")
        assertTrue(v.addressChanged(a, a.copy(remoteUrl = "https://other.test")))
        assertTrue(v.addressChanged(a, a.copy(remoteUrl = "http://r.test")))
        assertTrue(v.addressChanged(a, a.copy(lanUrl = "http://l.test:8973")))
        assertTrue(v.addressChanged(a, a.copy(lanUrl = "")))
    }
}
