package com.muthuraj.cams.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM with a non-exportable AndroidKeyStore key; ciphertexts (IV + data, Base64)
 * in a private SharedPreferences file. (EncryptedSharedPreferences is deprecated.)
 *
 * - Keystore work stays off the main thread: values are cached in memory, [put]/[remove]
 *   update the cache and encrypt + write on a single background thread (in order), and the
 *   first [get]s happen while the app graph is built on a background thread.
 * - A stored value is deleted only when it can never be decrypted again (wrong tag =
 *   AEADBadTagException, key gone or permanently invalidated). Any other (possibly
 *   transient) Keystore error returns null for now and keeps the value.
 * - Backups are off (allowBackup=false), so a restore can't leave undecryptable values.
 */
class AndroidSecureStore(context: Context) : SecureStore {
    private val prefs = context.getSharedPreferences("cams_secure", Context.MODE_PRIVATE)
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "cams-secure-store") }

    // plaintext cache; null value = known absent
    private val cache = HashMap<String, String?>()

    // Keystore load failures (UnrecoverableKeyException etc.), one strike per launch: only a
    // key that fails on KEY_FAILURE_LIMIT separate launches in a row is treated as broken
    // (a transient error after boot must not wipe the session). Count in plain prefs.
    private val meta = context.getSharedPreferences("cams_secure_meta", Context.MODE_PRIVATE)
    private val keyFailures = LaunchStrikes(
        KEY_FAILURE_LIMIT,
        load = { meta.getInt(KEY_FAILURE_LAUNCHES, 0) },
        save = { meta.edit().putInt(KEY_FAILURE_LAUNCHES, it).commit() },
    )

    @Synchronized
    private fun existingKey(): SecretKey? = try {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(ALIAS, null) as? SecretKey).also { keyFailures.succeed() }
    } catch (e: Exception) {
        if (keyFailures.fail()) resetBrokenKey(e)
        throw e
    }

    /**
     * The key failed to load on [KEY_FAILURE_LIMIT] launches in a row: delete it and every stored
     * value (they can't be decrypted without it); values this run still holds in memory are
     * written again under a new key. Otherwise the user signs in once more instead of
     * failing forever.
     */
    private fun resetBrokenKey(cause: Exception) {
        Log.w(TAG, "keystore key keeps failing, resetting the secure store", cause)
        try {
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.deleteEntry(ALIAS)
        } catch (e: Exception) {
            Log.w(TAG, "deleting the broken key failed", e)
        }
        prefs.edit().clear().apply()
        val known = synchronized(cache) { cache.filterValues { it != null } }
        known.forEach { (k, v) -> put(k, v!!) }
    }

    @Synchronized
    private fun keyForWriting(): SecretKey {
        existingKey()?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    override fun get(key: String): String? {
        synchronized(cache) { if (cache.containsKey(key)) return cache[key] }
        val stored = prefs.getString(key, null)
        val value = if (stored == null) null else decrypt(key, stored) ?: return null
        synchronized(cache) { if (!cache.containsKey(key)) cache[key] = value }
        return value
    }

    override fun lookup(key: String): SecureValue {
        get(key)?.let { return SecureValue.Found(it) }
        val cached = synchronized(cache) { cache.containsKey(key) }
        // not cached + still stored = the decrypt failed transiently (undecryptable ones are dropped)
        return if (!cached && prefs.contains(key)) SecureValue.Unreadable else SecureValue.Missing
    }

    /** null = not readable now (value kept unless it is permanently undecryptable). */
    private fun decrypt(key: String, stored: String): String? {
        val secretKey = try {
            existingKey()
        } catch (e: Exception) {
            Log.w(TAG, "keystore unavailable, keeping $key", e)
            return null
        }
        if (secretKey == null) {
            // the key is gone (app data partly restored, keystore reset): never decryptable
            dropUndecryptable(key)
            return null
        }
        return try {
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, bytes, 0, IV_SIZE))
            String(cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE), Charsets.UTF_8)
        } catch (e: AEADBadTagException) {
            dropUndecryptable(key)
            null
        } catch (e: KeyPermanentlyInvalidatedException) {
            dropUndecryptable(key)
            null
        } catch (e: IllegalArgumentException) {
            // not Base64 / too short: corrupt entry
            dropUndecryptable(key)
            null
        } catch (e: Exception) {
            Log.w(TAG, "decrypt failed, keeping $key", e)
            null
        }
    }

    private fun dropUndecryptable(key: String) {
        Log.w(TAG, "dropping undecryptable $key")
        prefs.edit().remove(key).apply()
    }

    override fun put(key: String, value: String) {
        synchronized(cache) { cache[key] = value }
        writer.execute {
            // a newer put/remove of the same key superseded this one
            if (synchronized(cache) { cache[key] } != value) return@execute
            try {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, keyForWriting())
                val iv = cipher.iv
                check(iv.size == IV_SIZE)
                val encrypted = iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
                prefs.edit().putString(key, Base64.encodeToString(encrypted, Base64.NO_WRAP)).apply()
            } catch (e: Exception) {
                // stays in memory for this run; the user signs in again after a restart
                Log.w(TAG, "encrypt failed for $key", e)
            }
        }
    }

    override fun remove(key: String) {
        synchronized(cache) { cache[key] = null }
        writer.execute { prefs.edit().remove(key).apply() }
    }

    private companion object {
        const val TAG = "CamsSecureStore"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "cams_session_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val KEY_FAILURE_LIMIT = 3
        const val KEY_FAILURE_LAUNCHES = "key_failure_launches"
    }
}
