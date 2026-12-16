package com.muthuraj.cams.data

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSLock
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import platform.darwin.OSStatus
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_sync

/**
 * Keychain generic-password items (service com.muthuraj.cams.session, account = key, data =
 * UTF-8 value: the layout multiplatform-settings' KeychainSettings used, so items of older
 * builds are found).
 *
 * - Accessibility (…AfterFirstUnlockThisDeviceOnly: background refreshes may need the token
 *   while the phone is locked; never synced to another device) is set only when an item is
 *   added or updated. Queries and deletes don't filter on it, so an item an older build
 *   stored with another accessibility is still read, updated (which moves it to ours) and
 *   deleted, instead of a second item shadowing it.
 * - Keychain I/O runs on a serial background queue (in order); values are cached in memory,
 *   so [put]/[remove] return at once and callers holding a lock never wait for the
 *   Keychain. The first [get] of a key reads the Keychain on the calling thread (startup).
 * - Keychain errors (e.g. -34018 in an unsigned simulator build without the keychain
 *   entitlement) never crash: reads return null, writes are logged and dropped, so the
 *   worst case is signing in again.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class KeychainSecureStore(private val service: String = SERVICE) : SecureStore {
    private val lock = NSLock()
    private val cache = HashMap<String, String?>() // null value = known absent
    private val queue = dispatch_queue_create("com.muthuraj.cams.keychain", null) // null attr = serial

    override fun get(key: String): String? {
        locked { if (cache.containsKey(key)) return cache[key] }
        val read = read(key)
        // a read error (e.g. locked device, -34018) is NOT cached as "absent": the next get retries
        if (read is ReadResult.Error) return locked { if (cache.containsKey(key)) cache[key] else null }
        val value = (read as? ReadResult.Found)?.value
        return locked {
            if (!cache.containsKey(key)) cache[key] = value
            cache[key]
        }
    }

    override fun lookup(key: String): SecureValue {
        locked { if (cache.containsKey(key)) return cache[key]?.let { SecureValue.Found(it) } ?: SecureValue.Missing }
        return when (read(key)) {
            ReadResult.Error -> SecureValue.Unreadable
            else -> get(key)?.let { SecureValue.Found(it) } ?: SecureValue.Missing
        }
    }

    private sealed interface ReadResult {
        data class Found(val value: String?) : ReadResult
        data object NotFound : ReadResult
        data object Error : ReadResult
    }

    override fun put(key: String, value: String) {
        locked { cache[key] = value }
        dispatch_async(queue) {
            // superseded by a newer put/remove of the same key
            if (locked { cache[key] } == value) write(key, value)
        }
    }

    override fun remove(key: String) {
        locked { cache[key] = null }
        dispatch_async(queue) {
            if (locked { cache.containsKey(key) && cache[key] == null }) delete(key)
        }
    }

    /** Waits until the queued writes are done (tests). */
    fun flush() {
        dispatch_sync(queue) {}
    }

    /** Drops the memory cache so the next [get] reads the Keychain (tests). */
    fun forgetCache() {
        flush()
        locked { cache.clear() }
    }

    private inline fun <T> locked(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    private fun read(key: String): ReadResult = memScoped {
        val query = itemQuery(key)
        CFDictionaryAddValue(query, kSecReturnData, kCFBooleanTrue)
        CFDictionaryAddValue(query, kSecMatchLimit, kSecMatchLimitOne)
        val result = alloc<CFTypeRefVar>()
        val status = SecItemCopyMatching(query, result.ptr)
        CFRelease(query)
        when (status) {
            errSecSuccess -> {
                val data = CFBridgingRelease(result.value) as? NSData
                ReadResult.Found(data?.let { NSString.create(data = it, encoding = NSUTF8StringEncoding)?.toString() })
            }
            errSecItemNotFound -> ReadResult.NotFound
            else -> {
                log("read", status)
                ReadResult.Error
            }
        }
    }

    private fun write(key: String, value: String) {
        @Suppress("CAST_NEVER_SUCCEEDS")
        val data = (value as NSString).dataUsingEncoding(NSUTF8StringEncoding) ?: return
        val query = itemQuery(key)
        val update = newDictionary()
        addObject(update, kSecValueData, data)
        CFDictionaryAddValue(update, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
        val updated = SecItemUpdate(query, update)
        CFRelease(update)
        if (updated == errSecSuccess) {
            CFRelease(query)
            return
        }
        if (updated != errSecItemNotFound) {
            // e.g. an item that can't be changed in place: replace it
            log("update", updated)
            SecItemDelete(query)
        }
        addObject(query, kSecValueData, data)
        CFDictionaryAddValue(query, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
        val added = SecItemAdd(query, null)
        CFRelease(query)
        if (added != errSecSuccess) log("add", added)
    }

    private fun delete(key: String) {
        val query = itemQuery(key)
        val status = SecItemDelete(query)
        CFRelease(query)
        if (status != errSecSuccess && status != errSecItemNotFound) log("delete", status)
    }

    /** class + service + account; deliberately NO kSecAttrAccessible (see the class doc). */
    private fun itemQuery(key: String): CFMutableDictionaryRef {
        val query = newDictionary()
        CFDictionaryAddValue(query, kSecClass, kSecClassGenericPassword)
        addObject(query, kSecAttrService, service)
        addObject(query, kSecAttrAccount, key)
        return query
    }

    private fun newDictionary(): CFMutableDictionaryRef =
        CFDictionaryCreateMutable(null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)!!

    /** Adds a Kotlin/ObjC object bridged to CF (the dictionary keeps its own reference). */
    private fun addObject(dict: CFMutableDictionaryRef, key: CFTypeRef?, value: Any) {
        val ref: CFTypeRef? = CFBridgingRetain(value)
        CFDictionaryAddValue(dict, key, ref)
        CFRelease(ref)
    }

    private fun log(op: String, status: OSStatus) {
        println("Cams: keychain $op failed: $status")
    }

    private companion object {
        const val SERVICE = "com.muthuraj.cams.session"
    }
}
