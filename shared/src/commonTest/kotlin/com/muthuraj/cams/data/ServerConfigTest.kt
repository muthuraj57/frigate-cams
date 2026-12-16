package com.muthuraj.cams.data

import com.russhwolf.settings.MapSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerConfigTest {
    private val baked = ConfigDefaults(
        lanUrl = "http://lan.test:8972",
        generic = false,
        remoteUrl = "https://remote.test",
        headerName = "X-Baked",
        headerValue = "baked-value",
        cameras = emptyList(),
    )
    private val generic = ConfigDefaults(lanUrl = "", remoteUrl = "", headerName = "", headerValue = "", cameras = emptyList(), generic = true)

    @Test
    fun bakedDefaultsUsedUntilSaved() {
        val s = AppSettings(MapSettings(), baked, InMemorySecureStore())
        val e = s.endpoints.value
        assertEquals("https://remote.test", e.remoteUrl)
        assertEquals("X-Baked" to "baked-value", e.secretHeaderFor("remote.test"))
        assertFalse(s.serverOverridden)
        assertTrue(s.hasBuiltInServer)
    }

    @Test
    fun genericBuildHasNoServer() {
        val s = AppSettings(MapSettings(), generic, InMemorySecureStore())
        assertFalse(s.endpoints.value.hasRemote)
        assertFalse(s.endpoints.value.hasLan)
        assertFalse(s.hasBuiltInServer)
    }

    @Test
    fun savedServerOverridesDefaults_headerInSecureStore() {
        val settings = MapSettings()
        val secure = InMemorySecureStore()
        AppSettings(settings, generic, secure).setServer(ServerConfig("https://r.test/", "", "X-Key", "v1"))
        // a new instance (app restart) reads it back
        val s = AppSettings(settings, generic, secure)
        val e = s.endpoints.value
        assertEquals("https://r.test", e.remoteUrl)
        assertEquals("X-Key" to "v1", e.secretHeaderFor("r.test"))
        assertNull(e.secretHeaderFor("other.test"))
        assertEquals("v1", secure.get("access_header_value"))
        assertFalse(settings.keys.any { settings.getStringOrNull(it) == "v1" }, "header value never in plain settings")
    }

    @Test
    fun clearingTheBakedHeaderSticks_resetRestores() {
        val settings = MapSettings()
        val secure = InMemorySecureStore()
        val s = AppSettings(settings, baked, secure)
        s.setServer(ServerConfig(baked.remoteUrl, baked.lanUrl, "", ""))
        assertNull(s.endpoints.value.secretHeaderFor("remote.test"))
        assertTrue(s.serverOverridden)
        assertNull(AppSettings(settings, baked, secure).endpoints.value.secretHeaderFor("remote.test"))
        s.resetServer()
        assertEquals("X-Baked" to "baked-value", s.endpoints.value.secretHeaderFor("remote.test"))
        assertFalse(s.serverOverridden)
    }

    @Test
    fun flagWithoutStoredValues_isNoOverride_andSurfaced() {
        val settings = MapSettings()
        settings.putString("header_mode", "custom")
        val s = AppSettings(settings, baked, InMemorySecureStore())
        assertEquals("X-Baked" to "baked-value", s.endpoints.value.secretHeaderFor("remote.test"))
        assertTrue(s.headerProblem != null)
    }

    @Test
    fun unreadableHeader_isKept_notSentThisRun() {
        val settings = MapSettings()
        val secure = object : SecureStore by InMemorySecureStore() {
            override fun lookup(key: String): SecureValue = SecureValue.Unreadable
        }
        AppSettings(settings, generic, InMemorySecureStore()).setServer(ServerConfig("https://r.test", "", "X-Key", "v1"))
        val s = AppSettings(settings, generic, secure)
        assertNull(s.endpoints.value.secretHeaderFor("r.test"))
        assertTrue(s.headerProblem != null)
        assertEquals("custom", settings.getStringOrNull("header_mode"), "the override is not cleared")
        // a save of the URLs only (header fields untouched) keeps the unreadable header
        s.setServer(ServerConfig("https://r2.test", "", "", ""), headerEdited = false)
        assertEquals("custom", settings.getStringOrNull("header_mode"))
        assertEquals("https://r2.test", s.endpoints.value.remoteUrl)
    }

    @Test
    fun freshInstallWipesOldSecrets_upgradeKeepsThem() {
        val secure = InMemorySecureStore().apply { put("frigate_token", "t"); put("access_header_value", "v") }
        // a fresh iOS install: the defaults hold system keys, none of the app's
        com.muthuraj.cams.di.wipeSecretsOnFreshInstall(MapSettings().apply { putString("AppleLanguages", "(en)") }, secure)
        assertNull(secure.get("frigate_token"))
        assertNull(secure.get("access_header_value"))

        val kept = InMemorySecureStore().apply { put("frigate_token", "t") }
        val upgraded = MapSettings().apply { putString("AppleLanguages", "(en)"); putString("video_aspects", "c:a=1.78") }
        com.muthuraj.cams.di.wipeSecretsOnFreshInstall(upgraded, kept)
        assertEquals("t", kept.get("frigate_token"))
        // marker set: a later launch never wipes
        com.muthuraj.cams.di.wipeSecretsOnFreshInstall(upgraded, kept)
        assertEquals("t", kept.get("frigate_token"))
    }

    @Test
    fun savingTheDefaultsKeepsNoOverride() {
        val s = AppSettings(MapSettings(), baked, InMemorySecureStore())
        s.setServer(ServerConfig(baked.remoteUrl, baked.lanUrl, baked.headerName, baked.headerValue))
        assertFalse(s.serverOverridden)
    }
}
