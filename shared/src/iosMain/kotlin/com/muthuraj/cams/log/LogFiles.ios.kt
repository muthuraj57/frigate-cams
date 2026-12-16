package com.muthuraj.cams.log

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSBundle
import platform.Foundation.NSFileHandle
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.closeFile
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Foundation.fileHandleForWritingAtPath
import platform.Foundation.seekToEndOfFile
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeData
import platform.Foundation.writeToFile
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIApplication
import platform.UIKit.UIDevice
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.UIKit.popoverPresentationController
import platform.posix.uname
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.fclose
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.posix.utsname

/** Rolling log in Application Support/logs (not shared with other apps). */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal class IosLogFiles : LogFiles {
    private val fm = NSFileManager.defaultManager
    private val dir: String = run {
        val base = (NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true).firstOrNull() as? String)
            ?: NSTemporaryDirectory()
        "$base/logs".also {
            fm.createDirectoryAtPath(it, withIntermediateDirectories = true, attributes = null, error = null)
            // diagnostics only: never in iCloud / device backups
            NSURL.fileURLWithPath(it).setResourceValue(true, forKey = NSURLIsExcludedFromBackupKey, error = null)
        }
    }
    private val current = "$dir/cams.log"
    private val previous = "$dir/cams.1.log"
    private val shareDir = NSTemporaryDirectory().trimEnd('/') + "/shared-logs"

    /**
     * POSIX append: NSFileHandle's seekToEndOfFile/writeData raise Objective-C exceptions on
     * I/O errors (e.g. a full disk) that Kotlin can't catch; fopen/fputs just return an error.
     */
    override fun append(text: String) {
        val f = fopen(current, "a") ?: return
        try {
            // a failed write (e.g. a full disk) drops this batch; logging never stops the app
            if (fputs(text, f) < 0) return
        } finally {
            fclose(f)
        }
    }

    override fun currentSize(): Long =
        (fm.attributesOfItemAtPath(current, error = null)?.get(NSFileSize) as? NSNumber)?.longLongValue ?: 0L

    override fun rotate() {
        fm.removeItemAtPath(previous, error = null)
        fm.moveItemAtPath(current, toPath = previous, error = null)
    }

    private fun read(path: String): String =
        if (fm.fileExistsAtPath(path)) NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null) ?: "" else ""

    override fun readAll(): String = read(previous) + read(current)

    /** The rolling files only: an export may be in a share sheet right now (overwritten next export). */
    override fun clear() {
        fm.removeItemAtPath(previous, error = null)
        fm.removeItemAtPath(current, error = null)
    }

    override fun writeShareFile(content: String): String {
        fm.removeItemAtPath(shareDir, error = null)
        fm.createDirectoryAtPath(shareDir, withIntermediateDirectories = true, attributes = null, error = null)
        val path = "$shareDir/cams-log.txt"
        NSString.create(string = content).writeToFile(path, atomically = true, encoding = NSUTF8StringEncoding, error = null)
        return path
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun machine(): String = memScoped {
    val u = alloc<utsname>()
    if (uname(u.ptr) == 0) u.machine.toKString() else UIDevice.currentDevice.model
}

/** Installs [AppLog] for this process (idempotent). */
fun installAppLog(secrets: () -> Collection<String>) {
    val info = NSBundle.mainBundle.infoDictionary
    val version = "${info?.get("CFBundleShortVersionString") ?: "?"} (${info?.get("CFBundleVersion") ?: "?"})"
    val device = UIDevice.currentDevice
    AppLog.install(
        IosLogFiles(),
        header = { "App: Cams $version\nDevice: ${device.model} ${machine()}\nOS: ${device.systemName} ${device.systemVersion}" },
        secrets = secrets,
    )
}

/** Presents the share sheet (UIActivityViewController) for [path] over the top view controller. */
internal fun shareLogFile(path: String) {
    val url = NSURL.fileURLWithPath(path)
    val window = UIApplication.sharedApplication.connectedScenes
        .filterIsInstance<UIWindowScene>()
        .flatMap { scene -> scene.windows.filterIsInstance<UIWindow>() }
        .firstOrNull { it.isKeyWindow() }
        ?: return
    var top: UIViewController = window.rootViewController ?: return
    while (true) top = top.presentedViewController ?: break
    val sheet = UIActivityViewController(activityItems = listOf(url), applicationActivities = null)
    // iPad: a popover needs an anchor
    sheet.popoverPresentationController?.sourceView = top.view
    top.presentViewController(sheet, animated = true, completion = null)
}
