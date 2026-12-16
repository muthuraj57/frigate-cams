package com.muthuraj.cams.log

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File

/** Rolling log in the app's private files dir (no backup: allowBackup=false). */
internal class AndroidLogFiles(context: Context) : LogFiles {
    private val dir = File(context.filesDir, "logs").apply { mkdirs() }
    private val current = File(dir, "cams.log")
    private val previous = File(dir, "cams.1.log")
    private val shareDir = File(context.cacheDir, "shared-logs")

    override fun append(text: String) {
        current.appendText(text)
    }

    override fun currentSize(): Long = current.length()

    override fun rotate() {
        previous.delete()
        current.renameTo(previous)
    }

    override fun readAll(): String =
        (if (previous.exists()) previous.readText() else "") + (if (current.exists()) current.readText() else "")

    /** The rolling files only: an export may be in a share sheet right now (overwritten next export). */
    override fun clear() {
        previous.delete()
        current.delete()
    }

    override fun writeShareFile(content: String): String {
        shareDir.mkdirs()
        shareDir.listFiles()?.forEach { it.delete() }
        val f = File(shareDir, "cams-log.txt")
        f.writeText(content)
        return f.absolutePath
    }
}

/** Installs [AppLog] for this process (idempotent). */
fun installAppLog(context: Context, secrets: () -> Collection<String>) {
    val app = context.applicationContext
    val version = runCatching {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        "${info.versionName} ($code)"
    }.getOrDefault("?")
    AppLog.install(
        AndroidLogFiles(app),
        header = {
            "App: Cams $version\nDevice: ${Build.MANUFACTURER} ${Build.MODEL}\nOS: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        },
        secrets = secrets,
    )
}

/** Opens the system share sheet for the exported log file (FileProvider authority `<package>.logs`). */
internal fun shareLogFile(context: Context, path: String) {
    val app = context.applicationContext
    val uri = FileProvider.getUriForFile(app, "${app.packageName}.logs", File(path))
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, "Cams log")
        clipData = ClipData.newRawUri("Cams log", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(send, "Share logs").apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(chooser)
}
