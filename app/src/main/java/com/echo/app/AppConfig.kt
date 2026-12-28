package com.echo.app

/** Single source of truth for the permanent ECHO website. */
object AppConfig {
    const val SITE_URL = "https://echobytepu.bond"

    /** Public, login-free endpoint that reports ECHO's newest published APK (same one AFTERPING reads). Used by UpdateCheck at every launch. */
    const val UPDATE_INFO_PATH = "/api/afterping/echo-app"


    /** Shadow Hunt location level. true = precise (FINE + COARSE declared; user may still pick approximate on Android 12+).
     *  false = approximate only (also remove ACCESS_FINE_LOCATION from AndroidManifest.xml). */
    const val SHADOW_HUNT_PRECISE_LOCATION = true

    /** Extra hosts that must load INSIDE the WebView (besides the ECHO site itself), e.g. a third-party sign-in page. Everything else outside ECHO opens in its app / the browser. */
    val IN_APP_HOSTS: Set<String> = emptySet()
}
