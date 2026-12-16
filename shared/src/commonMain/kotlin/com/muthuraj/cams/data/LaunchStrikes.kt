package com.muthuraj.cams.data

/**
 * Counts app launches (process runs) in which an operation failed, persisted through
 * [load]/[save], so a burst of failures in ONE launch (a transient Keystore hiccup right
 * after boot, many reads in a row) counts once.
 *
 * - [fail]: the first failure of this launch is a strike; returns true exactly once, when
 *   that strike makes [threshold] launches in a row (the count then starts over).
 * - [succeed]: the operation worked, the streak ends.
 *
 * Used by the Android secure store: a Keystore key that fails on 3 separate launches is
 * treated as permanently broken (delete it and the values; the user signs in again once).
 * Not thread-safe: callers serialize (the store's key access is synchronized).
 */
class LaunchStrikes(
    private val threshold: Int,
    private val load: () -> Int,
    private val save: (Int) -> Unit,
) {
    init {
        require(threshold >= 1)
    }

    private var struckThisLaunch = false
    private var count: Int? = null

    val current: Int get() = count ?: load().also { count = it }

    fun fail(): Boolean {
        if (struckThisLaunch) return false
        struckThisLaunch = true
        val next = current + 1
        return if (next >= threshold) {
            store(0)
            true
        } else {
            store(next)
            false
        }
    }

    fun succeed() {
        if (current != 0) store(0)
    }

    private fun store(value: Int) {
        count = value
        save(value)
    }
}
