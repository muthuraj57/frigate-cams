package com.muthuraj.cams

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import com.muthuraj.cams.di.AndroidAppGraph
import com.muthuraj.cams.ui.App
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The app graph reads the Keystore-encrypted session, so it is built on a background
 * thread; until then (first launch of the process only) the window background shows.
 */
fun ComponentActivity.setAppContent() {
    val appContext = applicationContext
    setContent {
        val graph by produceState(AndroidAppGraph.peek()) {
            if (value == null) value = withContext(Dispatchers.IO) { AndroidAppGraph.get(appContext) }
        }
        graph?.let { App(it) } ?: Box(Modifier.fillMaxSize())
    }
}
