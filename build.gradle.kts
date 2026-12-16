plugins {
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidKmpLibrary) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinSerialization) apply false
}

// A generic build: local.properties sets no server (cams.remoteUrl, cams.lanUrl, cams.headerName
// all blank or missing), as on CI. Only such a build allows plain http to any host (users type
// their own LAN URL); a personal build allows it only for its baked plain-http LAN host.
extra["camsGeneric"] = run {
    val props = java.util.Properties()
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use(props::load)
    listOf("cams.remoteUrl", "cams.lanUrl", "cams.headerName").all { (props.getProperty(it) ?: "").isBlank() }
}

// Host of a plain-http cams.lanUrl (empty otherwise), shared by :androidApp (network security
// config) and :shared (iOS ATS exception): cleartext is allowed for exactly this host. Only a
// DNS name or IPv4 literal is accepted (no IPv6 / odd characters), so it is safe to write into
// XML and plist keys unescaped.
extra["camsLanHttpHost"] = run {
    val props = java.util.Properties()
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use(props::load)
    val url = (props.getProperty("cams.lanUrl") ?: "").trim()
    val scheme = url.substringBefore("://", "").lowercase()
    if (scheme != "http") return@run ""
    val host = url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
        .substringAfterLast('@').substringBefore(':').lowercase()
    if (Regex("""^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$""").matches(host)) host
    else {
        logger.warn("cams.lanUrl host is not a DNS name or IPv4 address: no cleartext exception generated")
        ""
    }
}
