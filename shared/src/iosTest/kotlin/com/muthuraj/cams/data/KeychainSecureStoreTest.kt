package com.muthuraj.cams.data

import com.russhwolf.settings.ExperimentalSettingsImplementation
import com.russhwolf.settings.KeychainSettings
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.CFBridgingRetain
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleWhenUnlocked
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Runs against the simulator's Keychain. A test binary without keychain access (-34018) skips:
 * the probe value can't be read back.
 */
@OptIn(ExperimentalSettingsImplementation::class, ExperimentalForeignApi::class)
class KeychainSecureStoreTest {
    private val service = "com.muthuraj.cams.test"

    private fun available(store: KeychainSecureStore): Boolean {
        store.put("probe", "1")
        store.forgetCache()
        val ok = store.get("probe") == "1"
        store.remove("probe")
        store.flush()
        if (!ok) println("Keychain not available in this test binary: skipped")
        return ok
    }

    @Test
    fun putGetRemove_roundTrip() {
        val store = KeychainSecureStore(service)
        if (!available(store)) return
        store.put("k", "välue ✓")
        store.forgetCache()
        assertEquals("välue ✓", store.get("k"))
        store.put("k", "v2")
        store.forgetCache()
        assertEquals("v2", store.get("k"))
        store.remove("k")
        store.forgetCache()
        assertNull(store.get("k"))
    }

    @Test
    fun itemOfAnOlderBuildWithAnotherAccessibility_isFoundUpdatedAndDeleted() {
        val store = KeychainSecureStore(service)
        if (!available(store)) return
        // an older build's item: same service/account, accessibility WhenUnlocked
        val old = KeychainSettings(
            kSecClass to kSecClassGenericPassword,
            kSecAttrService to CFBridgingRetain(service),
            kSecAttrAccessible to kSecAttrAccessibleWhenUnlocked,
        )
        old.putString("legacy", "old-value")
        assertEquals("old-value", store.get("legacy"))
        store.put("legacy", "new-value")
        store.forgetCache()
        assertEquals("new-value", store.get("legacy"))
        // updated in place (now ours): the old-accessibility query no longer matches it
        assertNull(old.getStringOrNull("legacy"), "no shadow item left with the old accessibility")
        store.remove("legacy")
        store.forgetCache()
        assertNull(store.get("legacy"))
    }
}
