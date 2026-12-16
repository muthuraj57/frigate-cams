package com.muthuraj.cams.net

import com.muthuraj.cams.config.CamsConfig

/** "Android" or "iOS". */
internal expect val platformName: String

/**
 * Explicit User-Agent for every request (Ktor, Coil, players): Cloudflare answers 403 to
 * some default library agents.
 */
val camsUserAgent: String get() = "Cams/${CamsConfig.APP_VERSION} ($platformName)"
