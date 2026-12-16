import java.util.Properties

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKmpLibrary)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinSerialization)
}

// ---- CamsConfig codegen (BuildKonfig equivalent, no extra plugin) ----------
// Personal values (server URLs, secret header) live in the gitignored
// local.properties, never in source, so the repo stays publishable. Missing keys
// generate empty strings and the app still builds (login screen lets you type the
// server). cams.testUser / cams.testPassword are deliberately NOT read here: they
// must never end up in the app.
val camsConfig: Map<String, String> = run {
    val props = Properties()
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use(props::load)
    linkedMapOf(
        "REMOTE_URL" to (props.getProperty("cams.remoteUrl") ?: "").trim().trimEnd('/'),
        "LAN_URL" to (props.getProperty("cams.lanUrl") ?: "").trim().trimEnd('/'),
        "HEADER_NAME" to (props.getProperty("cams.headerName") ?: "").trim(),
        "HEADER_VALUE" to (props.getProperty("cams.headerValue") ?: "").trim(),
        "CAMERAS" to (props.getProperty("cams.cameras") ?: "").trim(),
        // camera:gridStream:fullStream,... (go2rtc stream names for live HLS); blank = stream named like the camera
        "STREAMS" to (props.getProperty("cams.streams") ?: "").trim(),
        // camera:Tag,... short labels for event cards / chips (distinguishing word first); blank = full label
        "TAGS" to (props.getProperty("cams.tags") ?: "").trim(),
        "GENERIC" to (rootProject.extra["camsGeneric"] as Boolean).toString(),
        "CLEARTEXT_HOST" to (rootProject.extra["camsLanHttpHost"] as String),
        "APP_VERSION" to (providers.gradleProperty("cams.version").orNull ?: "0.0.0") +
            ((findProperty("ciBuildNumber") as String?)?.toIntOrNull()?.let { ".$it" } ?: ""),
    )
}

// Host of a plain-http LAN URL (empty otherwise; root build script): iOS adds an ATS exception
// for exactly this host at build time (iosApp build phase "ATS exception for the LAN host").
val lanHttpHost: String = rootProject.extra["camsLanHttpHost"] as String

// generic.txt = "true" for a generic build: http allowed everywhere (see the root build script)
val camsGeneric: Boolean = rootProject.extra["camsGeneric"] as Boolean
val generateIosLanHost by tasks.registering {
    val host = lanHttpHost
    val generic = camsGeneric
    val dir = layout.buildDirectory.dir("generated/cams-ios")
    inputs.property("host", host)
    inputs.property("generic", generic)
    outputs.dir(dir)
    doLast {
        dir.get().asFile.apply {
            mkdirs()
            resolve("lan-http-host.txt").writeText(host)
            resolve("generic.txt").writeText(generic.toString())
        }
    }
}
tasks.matching { it.name.startsWith("embedAndSign") }.configureEach { dependsOn(generateIosLanHost) }

val generateCamsConfig by tasks.registering {
    val values = camsConfig
    val outDir = layout.buildDirectory.dir("generated/camsconfig/kotlin")
    inputs.properties(values)
    outputs.dir(outDir)
    doLast {
        // local function: script-level functions break the configuration cache
        fun literal(v: String): String = buildString {
            append('"')
            for (c in v) when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '$' -> append("\\$")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> append(c)
            }
            append('"')
        }
        val target = outDir.get().asFile.resolve("com/muthuraj/cams/config/CamsConfig.kt")
        target.parentFile.mkdirs()
        target.writeText(
            buildString {
                appendLine("package com.muthuraj.cams.config")
                appendLine()
                appendLine("// Generated from local.properties by :shared:generateCamsConfig - do not edit.")
                appendLine("internal object CamsConfig {")
                values.forEach { (k, v) -> appendLine("    const val $k: String = ${literal(v)}") }
                appendLine("}")
            }
        )
    }
}

kotlin {
    androidLibrary {
        namespace = "com.muthuraj.cams.shared"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
        // logLive (android.util.Log) is called from common code under test
        withHostTest { isReturnDefaultValues = true }
    }

    listOf(
        iosArm64(),
        iosSimulatorArm64(),
    ).forEach { iosTarget ->
        iosTarget.binaries.framework {
            baseName = "ComposeApp"
            isStatic = true
            binaryOption("bundleId", "com.muthuraj.cams")
        }
    }

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    sourceSets {
        commonMain {
            kotlin.srcDir(generateCamsConfig)
            dependencies {
                implementation(compose.runtime)
                implementation(compose.foundation)
                implementation(compose.material3)
                implementation(compose.ui)
                implementation(compose.components.resources)
                implementation(libs.jb.lifecycle.viewmodel.compose)
                implementation(libs.jb.lifecycle.runtime.compose)
                implementation(libs.jb.navigation.compose)
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.kotlinx.datetime)
                implementation(libs.ktor.client.core)
                implementation(libs.ktor.client.content.negotiation)
                implementation(libs.ktor.serialization.kotlinx.json)
                implementation(libs.coil.compose)
                implementation(libs.coil.network.ktor3)
                implementation(libs.multiplatform.settings)
                implementation(libs.material.icons.core)
                implementation(libs.compose.ui.backhandler)
            }
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
            implementation(libs.multiplatform.settings.test)
        }
        androidMain.dependencies {
            api(libs.androidx.activity.compose)
            implementation(libs.ktor.client.okhttp)
            implementation(libs.media3.exoplayer)
            implementation(libs.media3.exoplayer.hls)
            implementation(libs.media3.datasource.okhttp)
            implementation(libs.androidx.window)
        }
        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }
    }
}
