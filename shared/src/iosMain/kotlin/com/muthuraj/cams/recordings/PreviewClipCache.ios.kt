package com.muthuraj.cams.recordings

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSData
import platform.Foundation.NSDataWritingAtomic
import platform.Foundation.NSDataWritingFileProtectionComplete
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileProtectionComplete
import platform.Foundation.NSFileProtectionKey
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.writeToFile

/**
 * Up to [MAX_FILES] preview mp4s (~3.5 MB each) in Caches/preview-clips, least recently used
 * evicted, written with NSFileProtectionComplete (camera pictures: unreadable while the phone
 * is locked). The index lives in memory: files left from an earlier launch are removed by
 * [prepare] (called off the main thread at launch; the cache only has to help within one
 * scrubbing session). Until then [localUrl] answers null and nothing is stored.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
actual object PreviewClipCache {
    private const val MAX_FILES = 8
    private val lock = platform.Foundation.NSLock()
    private val order = ArrayList<String>() // file names, most recent last
    private var dir: String? = null
    private var gen = 0

    actual val wantsFiles: Boolean = true

    actual val generation: Int get() = locked { gen }

    /** Creates the (emptied) directory once; under [lock]. */
    private fun ensureDir(): String? {
        dir?.let { return it }
        val caches = NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).firstOrNull() as? String ?: return null
        val d = "$caches/preview-clips"
        val fm = NSFileManager.defaultManager
        fm.removeItemAtPath(d, null)
        fm.createDirectoryAtPath(
            d,
            withIntermediateDirectories = true,
            attributes = mapOf<Any?, Any?>(NSFileProtectionKey to NSFileProtectionComplete),
            error = null,
        )
        dir = d
        return d
    }

    private fun nameOf(path: String): String =
        path.trimStart('/').map { if (it.isLetterOrDigit() || it == '.' || it == '-') it else '_' }.joinToString("")

    actual fun prepare() {
        locked { ensureDir() }
    }

    actual fun localUrl(path: String): String? = locked {
        val d = dir ?: return@locked null // not prepared yet: no disk work on the main thread
        val name = nameOf(path)
        if (!order.remove(name)) return@locked null
        order += name
        NSURL.fileURLWithPath("$d/$name").absoluteString
    }

    actual fun store(path: String, bytes: ByteArray, generation: Int): Boolean {
        if (bytes.isEmpty()) return false
        return locked {
            if (generation != gen) return@locked false // signed out meanwhile
            val d = ensureDir() ?: return@locked false
            val name = nameOf(path)
            val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
            val options = NSDataWritingAtomic or NSDataWritingFileProtectionComplete
            if (!data.writeToFile("$d/$name", options = options, error = null)) return@locked false
            order.remove(name)
            order += name
            while (order.size > MAX_FILES) NSFileManager.defaultManager.removeItemAtPath("$d/${order.removeAt(0)}", null)
            true
        }
    }

    actual fun clear() {
        locked {
            gen++
            order.clear()
            dir = null
            ensureDir() // removes and recreates the directory
        }
    }

    private inline fun <T> locked(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }
}
