package com.muthuraj.cams.log

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppLogTest {
    private class MemFiles : LogFiles {
        var current = StringBuilder()
        var previous = ""
        var shared = ""
        override fun append(text: String) { current.append(text) }
        override fun currentSize(): Long = current.length.toLong()
        override fun rotate() { previous = current.toString(); current = StringBuilder() }
        override fun readAll(): String = previous + current
        override fun clear() { previous = ""; current = StringBuilder() }
        override fun writeShareFile(content: String): String { shared = content; return "mem://share" }
    }

    @Test
    fun exportHasHeaderAndRedactedLines() = runTest {
        val files = MemFiles()
        AppLog.install(files, header = { "App: Cams 9.9 (1)\nDevice: Test\nOS: Test 1" }, secrets = { listOf("hdr-secret-value") })
        AppLog.log("http GET /api/x?token=abc -> 200 (remote) hdr-secret-value")
        val path = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { AppLog.exportForShare() }
        assertTrue(path != null)
        val text = files.shared
        assertTrue(text.startsWith("Cams log\nApp: Cams 9.9 (1)\nDevice: Test\nOS: Test 1"), text)
        assertTrue("http GET /api/x?token=<redacted> -> 200 (remote) <redacted>" in text, text)
        assertFalse("hdr-secret-value" in text)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { AppLog.clear() }
        assertFalse("http GET" in files.readAll())
    }
}
