package com.echo.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Phase 1 - launch-time update DETECTION only (no UI, no download, no install).
 *
 * Reuses the server's existing public ECHO release door, the same one AFTERPING uses to read ECHO's latest APK:
 *   GET {SITE_URL}/api/afterping/echo-app   (no login, not closed by Infinity Mode, nothing recorded per user)
 *   -> { available, version_name, version_code, package, size_bytes, sha256, download_url, changelog[], published_at }
 * No server change is needed. The comparison is the same one AFTERPING's update API makes: server version_code > installed versionCode.
 *
 * Safety contract: run() returns immediately (work happens on a background daemon thread), every failure is swallowed into
 * [Result.Unavailable], and nothing here can delay or block the WebView / normal startup.
 */
object UpdateCheck {
    private const val TAG = "EchoUpdateCheck"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 8_000
    private const val MAX_BODY_BYTES = 64 * 1024   // the JSON is tiny; anything bigger is not our endpoint

    /** What the server says the newest published ECHO APK is (everything Phase 2 needs to download and verify it). */
    data class Info(
        val versionCode: Long,
        val versionName: String,
        val packageName: String,
        val downloadUrl: String,
        val sha256: String?,
        val sizeBytes: Long,
        val changelog: List<String>,
        val publishedAt: String?,
        /** Server policy for THIS device's installed versionCode: true = blocking gate (no Later, no dismissal, no app access until installed). */
        val mandatory: Boolean = false,
        val minSupportedVersionCode: Long = 0L
    )

    sealed class Result {
        /** Installed versionCode == latest published versionCode (or the server has nothing newer). Do nothing. */
        data class UpToDate(val installed: Long, val latest: Long) : Result()
        /** Server has a higher versionCode. Hand [info] to the next phase. */
        data class UpdateAvailable(val installed: Long, val info: Info) : Result()
        /** The server says a mandatory update is required but its package data cannot be trusted (foreign download host, missing checksum). Stay gated; never download. */
        data class MandatoryUnverified(val installed: Long, val reason: String) : Result()
        /** Offline, timeout, HTTP/JSON error, nothing published, or an unusable reply. Never an error to the user. */
        data class Unavailable(val reason: String) : Result()
    }

    /** Latest outcome of this launch's check (null until it finishes). Phase 2 reads this or passes a listener to [run]. */
    @Volatile var last: Result? = null
        private set

    private val runLock = Any()
    private var running = false
    private var rerunRequested = false
    private var queuedCallback: ((Result) -> Unit)? = null

    /**
     * Starts a background check for each app-open event. If a request is already running,
     * queue one more check rather than silently dropping the new launch/foreground event.
     * Returns immediately; [onResult] is invoked on the main thread.
     */
    fun run(ctx: Context, onResult: ((Result) -> Unit)? = null) {
        synchronized(runLock) {
            if (running) {
                rerunRequested = true
                if (onResult != null) queuedCallback = onResult
                return
            }
            running = true
        }
        val app = ctx.applicationContext
        try {
            val t = Thread {
                var callback = onResult
                while (true) {
                    val res = try { check(app) } catch (e: Throwable) { Result.Unavailable("unexpected: ${e.javaClass.simpleName}") }
                    last = res
                    Log.i(TAG, when (res) {
                        is Result.UpToDate -> "up to date (installed ${res.installed}, server ${res.latest})"
                        is Result.UpdateAvailable -> "update available: installed ${res.installed} -> server ${res.info.versionCode} (${res.info.versionName})"
                        is Result.MandatoryUnverified -> "mandatory update cannot be verified: ${res.reason}"
                        is Result.Unavailable -> "no result: ${res.reason}"
                    })
                    val resultCallback = callback
                    if (resultCallback != null) Handler(Looper.getMainLooper()).post {
                        try { resultCallback(res) } catch (e: Throwable) { Log.w(TAG, "listener failed", e) }
                    }
                    val again = synchronized(runLock) {
                        if (rerunRequested) {
                            rerunRequested = false
                            callback = queuedCallback ?: callback
                            queuedCallback = null
                            true
                        } else {
                            running = false
                            false
                        }
                    }
                    if (!again) break
                }
            }
            t.isDaemon = true
            t.name = "echo-update-check"
            t.start()
        } catch (e: Throwable) {
            synchronized(runLock) { running = false; rerunRequested = false; queuedCallback = null }
        }   // could not start the thread: normal startup continues
    }

    @Suppress("DEPRECATION")
    internal fun installedVersionCode(ctx: Context): Long? = try {
        val i = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) i.longVersionCode else i.versionCode.toLong()
    } catch (e: Exception) { null }

    private fun check(ctx: Context): Result {
        val installed = installedVersionCode(ctx) ?: return Result.Unavailable("installed versionCode unreadable")
        val body = fetch(AppConfig.SITE_URL + AppConfig.UPDATE_INFO_PATH + "?current=" + installed) ?: return Result.Unavailable("server unreachable or bad response")
        return decide(installed, body, ctx.packageName)
    }

    /** Pure decision (no Android calls except what is passed in): parse the server JSON and compare against [installed]. */
    internal fun decide(installed: Long, body: String, ownPackage: String): Result {
        val j = try { JSONObject(body) } catch (e: Exception) { return Result.Unavailable("invalid JSON") }
        if (!j.optBoolean("available", false)) return Result.Unavailable("no APK published")
        val code = j.optLong("version_code", -1L)
        if (code < 1L) return Result.Unavailable("server versionCode missing")
        val pkg = j.optString("package", "")
        if (pkg != ownPackage) return Result.Unavailable("server APK is for a different package")   // never offer a foreign APK as an ECHO update
        if (code <= installed) return Result.UpToDate(installed, code)   // equal: do nothing. Lower (server rolled back): also nothing, Android refuses downgrades anyway

        val minSupported = j.optLong("minimum_supported_version_code", 0L)
        // The server decides from the versionCode we sent; a floor above the installed build also forces the gate (defence in depth). Never mandatory for a lower/equal server code (handled above).
        val mandatory = j.optBoolean("mandatory", false) || minSupported > installed
        val url = j.optString("download_url", "")
        val sha = j.optString("sha256", "").lowercase().takeIf { Regex("[0-9a-f]{64}").matches(it) }
        fun refuse(why: String): Result = if (mandatory) Result.MandatoryUnverified(installed, why) else Result.Unavailable(why)
        if (!isTrustedDownloadUrl(url)) return refuse("server download_url missing or not on the ECHO host over https (check AFTERPING_PUBLIC_BASE on the server)")   // unexpected host: never silently accepted
        if (sha == null) return refuse("server sha256 missing")
        val log = ArrayList<String>()
        j.optJSONArray("changelog")?.let { a -> for (n in 0 until a.length()) a.optString(n, "").trim().takeIf { it.isNotEmpty() }?.let { log.add(it) } }
        return Result.UpdateAvailable(installed, Info(
            versionCode = code,
            versionName = j.optString("version_name", "").ifBlank { code.toString() },
            packageName = pkg,
            downloadUrl = url,
            sha256 = sha,
            sizeBytes = j.optLong("size_bytes", 0L),
            changelog = log,
            publishedAt = j.optString("published_at", "").takeIf { it.isNotBlank() },
            mandatory = mandatory,
            minSupportedVersionCode = minSupported
        ))
    }

    /** The APK must come from the ECHO host over https: a tampered reply can not point Phase 2 at somewhere else. */
    internal fun isTrustedDownloadUrl(u: String): Boolean = try {
        val x = URL(u); val site = URL(AppConfig.SITE_URL)
        x.protocol == "https" && x.host.equals(site.host, ignoreCase = true)
    } catch (e: Exception) { false }

    /** GET with hard timeouts. Returns the body for HTTP 200 only; null for anything else (offline, DNS, timeout, 4xx/5xx, oversize). */
    private fun fetch(url: String): String? {
        var c: HttpURLConnection? = null
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false   // the endpoint answers directly; a redirect would mean a captive portal / wrong host
                useCaches = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Cache-Control", "no-cache")
            }
            c = conn
            if (conn.responseCode != 200) return null
            conn.inputStream.use { ins ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BODY_BYTES) return null
                }
                out.toString("UTF-8")
            }
        } catch (e: Throwable) { null } finally { try { c?.disconnect() } catch (_: Throwable) {} }
    }
}
