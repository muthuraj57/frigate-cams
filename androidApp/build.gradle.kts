import java.util.Properties

plugins {
    alias(libs.plugins.androidApplication)
}

// Cleartext (http): a personal build (server keys in the gitignored local.properties, root build
// script) allows it ONLY for its plain-http cams.lanUrl host, if any - release builds too. A
// generic build (no server keys, e.g. CI) allows it everywhere: users type their own home network
// URL, often plain http on a LAN IP (the app warns about a plain-http remote URL).
// Debug builds also allow the host loopback for tools/fake_frigate.py.
val lanHttpHost: String = rootProject.extra["camsLanHttpHost"] as String
val camsGeneric: Boolean = rootProject.extra["camsGeneric"] as Boolean

abstract class GenerateNetworkSecurityConfig : DefaultTask() {
    @get:Input abstract val cleartextHosts: ListProperty<String>
    @get:Input abstract val cleartextEverywhere: Property<Boolean>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val domains = cleartextHosts.get().filter { it.isNotBlank() }.joinToString("") {
            "\n        <domain includeSubdomains=\"false\">$it</domain>"
        }
        val domainConfig = if (domains.isEmpty()) "" else
            "\n    <domain-config cleartextTrafficPermitted=\"true\">$domains\n    </domain-config>"
        val file = outputDir.get().asFile.resolve("xml/network_security_config.xml")
        file.parentFile.mkdirs()
        file.writeText(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<!-- Generated at build time (cams.lanUrl) - do not edit. -->\n" +
                "<network-security-config>\n" +
                "    <base-config cleartextTrafficPermitted=\"${cleartextEverywhere.get()}\" />$domainConfig\n" +
                "</network-security-config>\n"
        )
    }
}

androidComponents {
    onVariants { variant ->
        val debugHosts = if (variant.buildType == "debug") listOf("10.0.2.2", "127.0.0.1", "localhost") else emptyList()
        val task = tasks.register<GenerateNetworkSecurityConfig>(
            "generate${variant.name.replaceFirstChar { it.uppercase() }}NetworkSecurityConfig"
        ) {
            cleartextHosts.set(listOf(lanHttpHost) + debugHosts)
            cleartextEverywhere.set(camsGeneric)
        }
        variant.sources.res?.addGeneratedSourceDirectory(task, GenerateNetworkSecurityConfig::outputDir)
    }
}

// Release signing from the gitignored keystore.properties (storeFile, storePassword, keyAlias,
// keyPassword; see README) or, on CI, from environment variables fed by GitHub Actions secrets
// (KEYSTORE_FILE, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD). Neither = unsigned release APK.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
val signing: Map<String, String>? = when {
    keystoreProps.getProperty("storeFile") != null ->
        listOf("storeFile", "storePassword", "keyAlias", "keyPassword").associateWith { keystoreProps.getProperty(it).orEmpty() }
    System.getenv("KEYSTORE_FILE") != null -> mapOf(
        "storeFile" to System.getenv("KEYSTORE_FILE"),
        "storePassword" to System.getenv("KEYSTORE_PASSWORD").orEmpty(),
        "keyAlias" to System.getenv("KEY_ALIAS").orEmpty(),
        "keyPassword" to System.getenv("KEY_PASSWORD").orEmpty(),
    )
    else -> null
}

// Versioning: cams.version (gradle.properties) + versionCode below for local builds.
// `-PciBuildNumber=N` (GitHub run number) gives every CI release a unique, increasing
// versionCode (100 + N) and the name <cams.version>.<N>, so phones accept it as an upgrade.
val ciBuildNumber = (findProperty("ciBuildNumber") as String?)?.toIntOrNull()
val baseVersion = providers.gradleProperty("cams.version").get()

android {
    namespace = "com.muthuraj.cams"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.muthuraj.cams"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        // generic (public/CI) builds get their own id: they never collide with or block upgrades
        // of a personal build (local.properties) installed on the same phone
        if (camsGeneric) applicationIdSuffix = ".public"
        versionCode = ciBuildNumber?.let { 100 + it } ?: 15
        versionName = ciBuildNumber?.let { "$baseVersion.$it" } ?: baseVersion
    }
    signingConfigs {
        signing?.let { cfg ->
            create("release") {
                storeFile = rootProject.file(cfg.getValue("storeFile"))
                storePassword = cfg.getValue("storePassword")
                keyAlias = cfg.getValue("keyAlias")
                keyPassword = cfg.getValue("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            signingConfigs.findByName("release")?.let { signingConfig = it }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
}

dependencies {
    implementation(project(":shared"))
}
