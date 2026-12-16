package com.muthuraj.cams.data

/**
 * Small encrypted key/value store for the Frigate credentials and token.
 * Android: AES-GCM with a non-exportable AndroidKeyStore key. iOS: Keychain.
 */
interface SecureStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)

    /** Like [get], but tells a missing value from one that exists and can't be read right now. */
    fun lookup(key: String): SecureValue = get(key)?.let { SecureValue.Found(it) } ?: SecureValue.Missing
}

sealed interface SecureValue {
    data class Found(val value: String) : SecureValue
    data object Missing : SecureValue

    /** Stored, but not readable now (e.g. a transient Keystore/Keychain error): keep it. */
    data object Unreadable : SecureValue
}

class InMemorySecureStore : SecureStore {
    private val map = mutableMapOf<String, String>()
    override fun get(key: String): String? = map[key]
    override fun put(key: String, value: String) { map[key] = value }
    override fun remove(key: String) { map.remove(key) }
}
