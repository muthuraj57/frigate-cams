package com.muthuraj.cams.recordings

/**
 * Cache of the hourly preview mp4s (scrubbing revisits them a lot), keyed by their path so
 * the LAN and remote URLs share entries. Android: ExoPlayer's disk cache inside the player
 * ([wantsFiles] false, [localUrl] always null). iOS: a few whole files; a miss streams the clip
 * and downloads it in the background, later visits play it from disk.
 * [clear] on sign-out.
 */
expect object PreviewClipCache {
    /** true: whole clips should be downloaded, [store]d and played from [localUrl]. */
    val wantsFiles: Boolean

    /**
     * Bumped by [clear]. A download started under an older generation is dropped by [store]
     * (sign-out while a clip was downloading must not leave it on disk).
     */
    val generation: Int

    /** A local URL of [path] (`/clips/previews/...`) if cached, else null. No disk I/O. */
    fun localUrl(path: String): String?

    /** Blocking (disk): call off the main thread. False if not stored (old generation, I/O error). */
    fun store(path: String, bytes: ByteArray, generation: Int): Boolean

    /** Blocking (disk): call off the main thread. Wipes files left by an earlier launch. */
    fun prepare()

    /** Blocking (disk): call off the main thread. */
    fun clear()
}
