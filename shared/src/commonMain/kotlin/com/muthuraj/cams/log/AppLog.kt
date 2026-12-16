package com.muthuraj.cams.log

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock

/**
 * Platform file operations for the rolling log (Android: java.io in the app's files dir;
 * iOS: POSIX in Application Support). Paths are owned by the implementation.
 */
interface LogFiles {
    /** Appends [text] to the current file. */
    fun append(text: String)

    /** Size of the current file in bytes (0 when missing). */
    fun currentSize(): Long

    /** The current file becomes the previous one (an older previous file is dropped). */
    fun rotate()

    /** Previous + current file contents, oldest first ("" when empty). */
    fun readAll(): String

    fun clear()

    /** Writes [content] to a fresh file meant for sharing and returns its path. */
    fun writeShareFile(content: String): String
}

/**
 * The app's own rolling log: every [com.muthuraj.cams.live.logLive] line (player events, route
 * decisions, HTTP status codes, errors), redacted ([LogRedactor]) before it is stored. Two files
 * of [MAX_FILE_BYTES] each (current + previous). Writes happen on one background worker; lines
 * logged before [install] are kept in memory (bounded) and written once it runs.
 *
 * Never log header values, cookies, tokens or passwords on purpose; the redactor is the
 * safety net (it also removes the values [secrets] returns: header name/value, token, password).
 */
object AppLog {
    private const val MAX_FILE_BYTES = 1_500_000L
    private const val QUEUE = 4096

    /** Lines (String) and flush markers (CompletableDeferred). */
    private val queue = Channel<Any>(QUEUE, BufferOverflow.DROP_OLDEST)
    private var files: LogFiles? = null
    private var secrets: () -> Collection<String> = { emptyList() }
    private var header: () -> String = { "" }
    private val io = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + io)

    /** Once per process, as early as possible. [header]: app version, device, OS. */
    fun install(files: LogFiles, header: () -> String, secrets: () -> Collection<String>) {
        if (this.files != null) return
        this.files = files
        this.header = header
        this.secrets = secrets
        scope.launch {
            val batch = StringBuilder()
            val markers = mutableListOf<CompletableDeferred<Unit>>()
            for (first in queue) {
                var next: Any? = first
                while (next != null) {
                    @Suppress("UNCHECKED_CAST")
                    if (next is String) batch.append(next) else (next as? CompletableDeferred<Unit>)?.let(markers::add)
                    if (batch.length > 64_000) break
                    next = queue.tryReceive().getOrNull()
                }
                if (batch.isNotEmpty()) {
                    runCatching {
                        files.append(batch.toString())
                        if (files.currentSize() > MAX_FILE_BYTES) files.rotate()
                    }
                    batch.clear()
                }
                markers.forEach { it.complete(Unit) }
                markers.clear()
            }
        }
        log("log started: ${header().lineSequence().joinToString(" | ")}")
    }

    /** Redacts and queues one line (any thread, never blocks). */
    fun log(message: String) {
        val now = Clock.System.now()
        val t = now.toLocalDateTime(TimeZone.currentSystemDefault())
        val ms = (now.toEpochMilliseconds() % 1000).toString().padStart(3, '0')
        val stamp = "${t.date} ${t.hour.pad()}:${t.minute.pad()}:${t.second.pad()}.$ms"
        val clean = runCatching { LogRedactor.redact(message, secrets()) }.getOrDefault("<log line dropped: redaction failed>")
        queue.trySend("$stamp $clean\n")
    }

    /** Header + both files, written to a share file; returns its path (null: logging not installed). */
    suspend fun exportForShare(): String? {
        val f = files ?: return null
        flush()
        return withContext(io) {
            val body = runCatching { f.readAll() }.getOrDefault("")
            val text = buildString {
                appendLine("Cams log")
                appendLine(header())
                appendLine("-----")
                // every line was redacted when it was logged; lines logged before install() had
                // no secrets to mask yet: one cheap literal pass over the whole body for them
                append(runCatching { LogRedactor.redactLiterals(body, secrets()) }.getOrDefault(body))
            }
            f.writeShareFile(text)
        }
    }

    suspend fun clear() {
        val f = files ?: return
        flush()
        withContext(io) { runCatching { f.clear() } }
        log("log cleared")
    }

    /** Waits until lines queued so far are written (best effort). */
    private suspend fun flush() {
        val done = CompletableDeferred<Unit>()
        queue.trySend(done)
        withTimeoutOrNull(2_000) { done.await() }
    }

    private fun Int.pad() = toString().padStart(2, '0')
}
