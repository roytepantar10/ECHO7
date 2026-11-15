package com.echo.app

/** Single source of truth for the permanent ECHO website. */
object AppConfig {
    const val SITE_URL = "https://echobytepu.bond"

    /** Shadow Hunt location level. true = precise (FINE + COARSE declared; user may still pick approximate on Android 12+).
     *  false = approximate only (also remove ACCESS_FINE_LOCATION from AndroidManifest.xml). */
    const val SHADOW_HUNT_PRECISE_LOCATION = true
}
