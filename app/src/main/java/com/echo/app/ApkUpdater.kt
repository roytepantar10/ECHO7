package com.echo.app

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.widget.Toast
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * In-app ECHO update: download the APK from the ECHO site, check it is a real, newer, same-package, same-signature ECHO build,
 * then hand it to Android's PackageInstaller (native "Update" screen). Never uninstalls, never clears data, never installs a second copy.
 *
 * Two independent flows share the download step. Once the APK is downloaded its package name decides the flow:
 *  - package == ECHO's own  -> ECHO update flow (verify() + install(), unchanged)
 *  - any other package      -> external app flow (valid APK check, user confirms, Android's native install screen; APK kept on cancel)
 */
class ApkUpdater(private val act: Activity) {
    companion object {
        const val REQ_UNKNOWN_SOURCES = 7
        private const val ACTION_RESULT = "com.echo.app.APK_INSTALL_RESULT"
        private const val FILE_NAME = "ECHO-update.apk"
        private const val TAG = "EchoApk"
        private const val STALE_APK_MS = 7L * 24 * 3600 * 1000   // old downloaded APKs and half-written .part files are removed at start
    }

    private val dlIds = HashSet<Long>()
    private var pendingFile: File? = null
    private var pendingExternal: ExternalApk? = null   // set only while waiting for "Install unknown apps" for an external APK
    /** Thrown by [reserveApkFile]; the message is already user-facing. */
    class ApkRefused(message: String) : Exception(message)
    private class ExternalApk(val file: File, val pkg: String, val label: String, val version: String?)
    private val externalSessions = HashMap<Int, ExternalApk>()   // PackageInstaller session id -> external APK it installs
    private var registered = false

    // ---- Update popup (Phase 2): progress-reporting download of ECHO's own update, then the SAME verify() + install() path below ----
    interface UpdateListener {
        fun onProgress(done: Long, total: Long)   // total <= 0: size unknown
        fun onWaiting(reason: String)             // DownloadManager paused (no network / retrying)
        fun onVerifying()                         // download finished, checking size + SHA-256 + signature
        fun onFailed(message: String)             // user-facing reason; the popup offers Try again
        fun onHandoff()                           // Android's installer (or the "allow installs" screen) now owns the flow
    }
    private var updateListener: UpdateListener? = null
    @Volatile private var updateDlId = -1L
    @Volatile private var apkDlId = -1L       // DownloadManager id of the in-flight http(s) APK download (THE LAB / any non-update APK)
    private var updateSeq = 0                     // bumps on every start/cancel: stale pollers and verifiers drop their result
    private val ui = Handler(Looper.getMainLooper())
    /** In-app progress card for http(s) APK downloads (set by MainActivity). Display only: the download / check / install flow does not depend on it. */
    @Volatile var overlay: DownloadOverlay? = null

    // System broadcast (download finished): must be exported to be delivered.
    private val dlReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            val id = i?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: -1L
            if (id >= 0 && dlIds.remove(id)) onDownloaded(id)
        }
    }
    // Install result: NOT exported, so only this app's own PendingIntent can reach it (it carries an Intent we launch).
    private val resultReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { if (i != null) onInstallStatus(i) }
    }

    fun register() {
        if (registered) return
        registered = true
        cleanStaleApks()
        val f1 = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        val f2 = IntentFilter(ACTION_RESULT)
        if (Build.VERSION.SDK_INT >= 33) {
            act.registerReceiver(dlReceiver, f1, Context.RECEIVER_EXPORTED)
            act.registerReceiver(resultReceiver, f2, Context.RECEIVER_NOT_EXPORTED)
        } else { act.registerReceiver(dlReceiver, f1); act.registerReceiver(resultReceiver, f2) }
    }

    fun unregister() {
        if (!registered) return
        registered = false
        cancelUpdate()
        try { act.unregisterReceiver(dlReceiver) } catch (e: Exception) {}
        try { act.unregisterReceiver(resultReceiver) } catch (e: Exception) {}
    }

    private fun toast(m: String) { Toast.makeText(act, m, Toast.LENGTH_LONG).show() }

    private fun fail(m: String, title: String = "ECHO update") {
        if (act.isFinishing || act.isDestroyed) { toast(m); return }
        AlertDialog.Builder(act).setTitle(title).setMessage(m).setPositiveButton("OK", null).show()
    }

    private fun safeName(n: String?): String {
        val c = (n ?: "").map { if (it.isISOControl() || "\\/:*?\"<>|".indexOf(it) >= 0) '_' else it }.joinToString("").trim()
        val base = c.ifEmpty { "download.apk" }
        return if (base.lowercase().endsWith(".apk")) base else "$base.apk"
    }

    // ---------------- 1. Download ----------------
    private fun apkDir(): File? {
        val d = act.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)   // app-private: no storage permission needed on any supported Android
        if (d == null) { Log.e(TAG, "getExternalFilesDir(DOWNLOADS) returned null (storage unmounted?)"); return null }
        if (!d.isDirectory && !d.mkdirs()) { Log.e(TAG, "cannot create APK directory ${d.path}"); return null }
        if (!d.canWrite()) { Log.e(TAG, "APK directory not writable: ${d.path}"); return null }
        return d
    }

    private fun dmActive(id: Long): Boolean {
        if (id < 0) return false
        return try {
            act.getSystemService(DownloadManager::class.java)?.query(DownloadManager.Query().setFilterById(id))?.use { c ->
                c.moveToFirst() && c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)).let {
                    it == DownloadManager.STATUS_PENDING || it == DownloadManager.STATUS_RUNNING || it == DownloadManager.STATUS_PAUSED
                }
            } ?: false
        } catch (e: Exception) { Log.w(TAG, "could not query download $id", e); false }
    }

    /** True while an APK (or ECHO update) download is really running; a finished / cancelled / removed one no longer blocks a new request. */
    private fun apkBusy() = dmActive(apkDlId) || dmActive(updateDlId)

    /** Removes half-written (.part) files and APKs older than a week from the private download dir. Runs once per activity start, off the main thread. */
    private fun cleanStaleApks() {
        Thread {
            try {
                val dir = act.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return@Thread
                val now = System.currentTimeMillis()
                dir.listFiles()?.forEach { f ->
                    val old = now - f.lastModified() > STALE_APK_MS
                    if (f.isFile && (f.name.endsWith(".part") || (f.name.endsWith(".apk") && old)) && !f.delete()) Log.w(TAG, "could not delete stale file ${f.name}")
                }
            } catch (e: Exception) { Log.w(TAG, "stale APK cleanup failed", e) }
        }.apply { isDaemon = true; name = "echo-apk-clean"; start() }
    }

    /**
     * Entry for every APK link. Only http/https reach DownloadManager: its Request throws for any other scheme, which is what used to show
     * "APK download could not start" for blob:/data: APKs. Those two schemes are transferred out of the page by BlobDownload (see [reserveApkFile] / [onApkReady]).
     */
    fun download(url: String, ua: String?, referer: String?, fileName: String? = null) {
        val u = url.trim()
        val scheme = try { Uri.parse(u).scheme?.lowercase() } catch (e: Exception) { Log.e(TAG, "unparsable APK link", e); null }
        when (scheme) {
            "http", "https" -> downloadHttp(u, ua, referer, fileName)
            "blob", "data" -> { Log.e(TAG, "download() received a $scheme: link; it must be transferred from the page"); fail("This APK link only exists inside the page and cannot be downloaded directly. Please try again from the page.", "APK download") }
            else -> { Log.e(TAG, "unsupported APK link scheme: $scheme"); fail("This kind of APK link is not supported (${scheme ?: "invalid link"}).", "APK download") }
        }
    }

    private fun downloadHttp(url: String, ua: String?, referer: String?, fileName: String?) {
        val uri = try { Uri.parse(url) } catch (e: Exception) { Log.e(TAG, "invalid APK url", e); fail("The APK link is not valid.", "APK download"); return }
        if (uri.host.isNullOrBlank()) { Log.e(TAG, "APK url has no host"); fail("The APK link is not valid.", "APK download"); return }
        val dm = act.getSystemService(DownloadManager::class.java)
        if (dm == null) { Log.e(TAG, "DownloadManager service is not available"); fail("Android's download service is not available on this phone (it may be disabled in Settings > Apps).", "APK download"); return }
        if (apkBusy()) { toast("An APK download is already in progress. Please wait for it to finish."); return }
        val dir = apkDir() ?: run { fail("Storage is not available, so the APK cannot be downloaded.", "APK download"); return }
        val name = safeName(fileName ?: FILE_NAME)
        val old = File(dir, name)
        if (old.exists() && !old.delete()) { Log.e(TAG, "cannot delete stale ${old.name}"); fail("An older copy of the APK could not be removed. Please try again.", "APK download"); return }   // never reuse a stale / partial file
        try {
            val req = DownloadManager.Request(uri)
            try { CookieManager.getInstance().getCookie(url)?.let { req.addRequestHeader("Cookie", it) } } catch (e: Exception) { Log.w(TAG, "cookies not attached", e) }   // login session of THAT url's host
            val agent = ua?.takeIf { it.isNotBlank() } ?: try { WebSettings.getDefaultUserAgent(act) } catch (e: Exception) { null }
            agent?.let { req.addRequestHeader("User-Agent", it) }
            referer?.takeIf { it.isNotBlank() }?.let { req.addRequestHeader("Referer", it) }
            req.setMimeType("application/vnd.android.package-archive")   // redirects (incl. http -> https) are followed by DownloadManager itself
            req.setTitle(name); req.setDescription("ECHO")
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            req.setDestinationInExternalFilesDir(act, Environment.DIRECTORY_DOWNLOADS, name)   // app-private: no storage permission needed
            val id = dm.enqueue(req)
            if (id < 0) { Log.e(TAG, "DownloadManager.enqueue returned $id"); fail("Android's download service refused to start the download. Please try again.", "APK download"); return }
            apkDlId = id; dlIds.add(id)
            if (overlay != null) trackApk(id, name) else toast("Downloading $name…")
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "enqueue rejected the APK request", e); fail("The APK link is not valid or not supported (${e.message ?: "bad request"}).", "APK download")
        } catch (e: SecurityException) {
            Log.e(TAG, "enqueue blocked by security exception", e); fail("Android blocked the download (${e.message ?: "permission denied"}).", "APK download")
        } catch (e: Exception) {
            Log.e(TAG, "enqueue failed", e); fail("The APK download could not start (${e.javaClass.simpleName}${e.message?.let { ": $it" } ?: ""}).", "APK download")
        }
    }

    // ---- blob:/data: APKs: the page streams the bytes into a private file (BlobDownload), then the SAME check + routing runs on it ----
    /** Called on the WebView bridge thread when a page-side APK transfer starts. Returns the final app-private file (stale copies and parts already removed). */
    @Throws(ApkRefused::class)
    fun reserveApkFile(name: String, size: Long): File {
        val dir = apkDir() ?: throw ApkRefused("Storage is not available, so the APK cannot be downloaded.")
        if (apkBusy()) throw ApkRefused("An APK download is already in progress. Please wait for it to finish.")
        if (size > 0 && dir.usableSpace in 0 until size) throw ApkRefused("Not enough storage space for this APK. Free some space and try again.")
        val f = File(dir, safeName(name))
        val part = File(dir, f.name + ".part")
        if ((f.exists() && !f.delete()) || (part.exists() && !part.delete())) { Log.e(TAG, "cannot delete stale ${f.name}"); throw ApkRefused("An older copy of the APK could not be removed. Please try again.") }
        return f
    }

    /** The user cancelled the progress card of an http(s) APK download (main thread). Stops only that DownloadManager job; the system removes its partial file. */
    fun cancelApkDownload(id: Long) {
        dlIds.remove(id)
        if (apkDlId == id) apkDlId = -1L
        try { act.getSystemService(DownloadManager::class.java)?.remove(id) } catch (e: Exception) { Log.w(TAG, "could not cancel APK download $id", e) }
    }

    /** A complete blob:/data: APK is on disk (any thread): continue on the main thread with the normal check + package routing. */
    fun onApkReady(file: File) { ui.post { route(file) } }

    /** Feeds the progress card from DownloadManager (main thread, 400 ms). Stops itself at the first final state. */
    private fun trackApk(id: Long, name: String) {
        val ov = overlay ?: return
        val key = "a$id"
        ov.start(key, name, -1L)
        val poll = object : Runnable {
            override fun run() {
                var again = true
                try {
                    val cur = act.getSystemService(DownloadManager::class.java)?.query(DownloadManager.Query().setFilterById(id))
                    if (cur == null) again = false
                    else cur.use { c ->
                        if (!c.moveToFirst()) { again = false; ov.dismiss(key) }
                        else {
                            val st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                            val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                            val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                            when (st) {
                                DownloadManager.STATUS_SUCCESSFUL -> { again = false; ov.success(key, name, "Download complete", total) }
                                DownloadManager.STATUS_FAILED -> { again = false; ov.failure(key, name, apkDownloadFailed(c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)))) }
                                DownloadManager.STATUS_PAUSED, DownloadManager.STATUS_PENDING -> ov.progress(key, done, total, "Waiting for connection")
                                else -> ov.progress(key, done, total)
                            }
                        }
                    }
                } catch (e: Exception) { again = false }
                if (again && !act.isFinishing && !act.isDestroyed) ui.postDelayed(this, 400)
            }
        }
        ui.post(poll)
    }

    private fun apkDownloadFailed(reason: Int): String = when (reason) {
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "Not enough storage space. Free some space and try again."
        DownloadManager.ERROR_DEVICE_NOT_FOUND, DownloadManager.ERROR_FILE_ERROR -> "Storage is not available. Please try again."
        DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "An older copy of the file is in the way. Please try again."
        DownloadManager.ERROR_HTTP_DATA_ERROR, DownloadManager.ERROR_CANNOT_RESUME, DownloadManager.ERROR_TOO_MANY_REDIRECTS, DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "Connection problem. Check your internet and try again."
        401, 403 -> "The server refused the download (error $reason). Please log in again."
        404 -> "The APK was not found on the server (error 404)."
        in 400..599 -> "The server could not provide the APK (error $reason)."
        else -> "The APK download failed (code $reason). Check your connection and try again."
    }

    private fun onDownloaded(id: Long) {
        if (id == apkDlId) apkDlId = -1L
        val dm = act.getSystemService(DownloadManager::class.java)
        if (dm == null) { Log.e(TAG, "DownloadManager unavailable in onDownloaded"); fail("Android's download service is not available, so the download could not be checked.", "APK download"); return }
        try {
            dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
                if (!c.moveToFirst()) { Log.e(TAG, "download $id not found"); fail("The APK download was not found. Please try again.", "APK download"); return }
                val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                if (status != DownloadManager.STATUS_SUCCESSFUL) {
                    val reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    Log.e(TAG, "APK download failed: status=$status reason=$reason")
                    try { dm.remove(id) } catch (e: Exception) { Log.w(TAG, "could not remove failed download", e) }   // also clears any partial file
                    fail(apkDownloadFailed(reason), "APK download")
                    return
                }
                val path = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))?.let { Uri.parse(it).path }
                val file = if (path != null) File(path) else null
                val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                if (file == null || !file.exists() || file.length() == 0L || (total > 0 && file.length() != total)) {
                    Log.e(TAG, "downloaded APK incomplete: exists=${file?.exists()} len=${file?.length()} expected=$total")
                    file?.delete(); fail("The downloaded APK is incomplete. Please download it again.", "APK download"); return
                }
                route(file)
            }
        } catch (e: Exception) {
            Log.e(TAG, "onDownloaded failed", e)
            fail("The downloaded APK could not be checked (${e.javaClass.simpleName}). Please download it again.", "APK download")
        }
    }

    /** Integrity check before anything is offered for install: a real, complete ZIP/APK container with a manifest. null = fine. */
    private fun apkProblem(file: File): String? {
        if (!file.isFile || file.length() == 0L) return "The downloaded APK is empty or missing. Please download it again."
        try {
            file.inputStream().use { ins ->
                val h = ByteArray(2)
                if (ins.read(h) < 2 || h[0] != 0x50.toByte() || h[1] != 0x4B.toByte()) return "The downloaded file is not an APK (wrong file type). Please download it again."
            }
            ZipFile(file).use { z -> if (z.getEntry("AndroidManifest.xml") == null) return "The downloaded file is not an APK (no app manifest inside). Please download it again." }
        } catch (e: Exception) { Log.e(TAG, "APK integrity check failed", e); return "The downloaded APK is incomplete or corrupted. Please download it again." }
        return null
    }

    // ---------------- 1a. Update-popup download (ECHO's own APK, from the server's update info) ----------------
    /** Downloads [info]'s APK with DownloadManager into the app-private Downloads dir (never into the WebView / site storage), reports progress to [l],
     *  checks size + SHA-256, then runs the normal ECHO update flow (verify() package/version/signature, then PackageInstaller). All [l] calls arrive on the main thread. */
    /** Set by UpdatePopup: called (main thread) when Android's installer reports cancel/failure for ECHO's own update, so a mandatory gate can offer the update again. */
    var onInstallFailed: ((String) -> Unit)? = null
    private var expectedCode = -1L   // versionCode the server promised for the file being verified

    fun downloadUpdate(info: UpdateCheck.Info, l: UpdateListener) {
        cancelUpdate()
        updateListener = l
        val seq = ++updateSeq
        val dir = act.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        if (dir == null) { failUpdate("Storage is not available, so the update cannot be downloaded."); return }
        val file = File(dir, FILE_NAME)
        Thread {
            // An earlier, complete and verified download of this exact build (e.g. install was cancelled) is reused instead of downloaded again.
            val reuse = try { info.sha256 != null && file.isFile && file.length() > 0 && (info.sizeBytes <= 0 || file.length() == info.sizeBytes) && sha256File(file) == info.sha256 } catch (e: Exception) { false }
            ui.post { if (seq == updateSeq) { if (reuse) finishUpdateDownload(file, info, seq) else startUpdateDownload(file, info, seq) } }
        }.apply { isDaemon = true; name = "echo-update-reuse"; start() }
    }

    /** Stops the popup's download (user pressed Cancel, or the activity is going away). Safe to call at any time. */
    fun cancelUpdate() {
        updateSeq++
        updateListener = null
        val id = updateDlId; updateDlId = -1L
        if (id >= 0) try { act.getSystemService(DownloadManager::class.java).remove(id) } catch (e: Exception) {}
    }

    private fun failUpdate(msg: String) {
        val l = updateListener; updateListener = null
        if (l != null) l.onFailed(msg) else fail(msg)
    }

    private fun handoffUpdate() { val l = updateListener; updateListener = null; l?.onHandoff() }

    private fun startUpdateDownload(file: File, info: UpdateCheck.Info, seq: Int) {
        try {
            file.delete()   // never reuse a stale / partial file
            val req = DownloadManager.Request(Uri.parse(info.downloadUrl))
            CookieManager.getInstance().getCookie(info.downloadUrl)?.let { req.addRequestHeader("Cookie", it) }
            req.setMimeType("application/vnd.android.package-archive")
            req.setTitle("ECHO ${info.versionName}"); req.setDescription("ECHO update")
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)   // shown while downloading only
            req.setAllowedOverMetered(true); req.setAllowedOverRoaming(true)
            req.setDestinationInExternalFilesDir(act, Environment.DIRECTORY_DOWNLOADS, FILE_NAME)   // app-private: no storage permission needed
            updateDlId = act.getSystemService(DownloadManager::class.java).enqueue(req)
            pollUpdate(file, info, seq)
        } catch (e: Exception) { failUpdate("The update download could not start. Please try again.") }
    }

    private fun pollUpdate(file: File, info: UpdateCheck.Info, seq: Int) {
        ui.postDelayed({
            if (seq != updateSeq) return@postDelayed
            var again = true
            try {
                act.getSystemService(DownloadManager::class.java).query(DownloadManager.Query().setFilterById(updateDlId))?.use { c ->
                    if (!c.moveToFirst()) { again = false; failUpdate("The download was removed. Please try again."); return@use }
                    val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    val reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    when (status) {
                        DownloadManager.STATUS_SUCCESSFUL -> { again = false; updateDlId = -1L; finishUpdateDownload(file, info, seq) }
                        DownloadManager.STATUS_FAILED -> { again = false; updateDlId = -1L; failUpdate(downloadFailText(reason)) }
                        DownloadManager.STATUS_PAUSED -> updateListener?.onWaiting("Waiting for a connection…")
                        else -> updateListener?.onProgress(done, if (total > 0) total else info.sizeBytes)
                    }
                }
            } catch (e: Exception) { again = false; failUpdate("The download could not be checked. Please try again.") }
            if (again && seq == updateSeq) pollUpdate(file, info, seq)
        }, 400)
    }

    private fun downloadFailText(reason: Int): String = when (reason) {
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "Not enough storage space. Free some space and try again."
        DownloadManager.ERROR_DEVICE_NOT_FOUND, DownloadManager.ERROR_FILE_ERROR -> "Storage is not available. Please try again."
        DownloadManager.ERROR_HTTP_DATA_ERROR, DownloadManager.ERROR_CANNOT_RESUME, DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "Connection problem. Check your internet and try again."
        in 400..599 -> "The server could not provide the update (error $reason). Please try again later."
        else -> "The download failed (code $reason). Check your connection and try again."
    }

    private fun finishUpdateDownload(file: File, info: UpdateCheck.Info, seq: Int) {
        updateListener?.onVerifying()
        Thread {
            val bad: String? = try {
                when {
                    !file.isFile || file.length() == 0L -> "The downloaded update is incomplete. Please try again."
                    info.sizeBytes > 0 && file.length() != info.sizeBytes -> "The downloaded update is incomplete. Please try again."
                    info.sha256 != null && sha256File(file) != info.sha256 -> "The downloaded update did not match the server's checksum, so it was discarded. Please try again."
                    else -> null
                }
            } catch (e: Exception) { "The downloaded update could not be checked. Please try again." }
            ui.post {
                if (seq != updateSeq) return@post
                if (bad != null) { file.delete(); failUpdate(bad) } else { expectedCode = info.versionCode; begin(file) }   // begin(): package + newer version + same signature, then Android's installer
            }
        }.apply { isDaemon = true; name = "echo-update-verify"; start() }
    }

    private fun sha256File(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins -> val buf = ByteArray(64 * 1024); while (true) { val n = ins.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // ---------------- 1b. Decide the flow from the APK's own package name ----------------
    @Suppress("DEPRECATION")
    private fun route(file: File) {
        apkProblem(file)?.let { Log.e(TAG, "rejected APK: $it"); file.delete(); fail(it, "APK download"); return }
        val pm = act.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val arch = try { pm.getPackageArchiveInfo(file.path, flags) ?: pm.getPackageArchiveInfo(file.path, 0) } catch (e: Exception) { Log.e(TAG, "getPackageArchiveInfo failed", e); null }
        if (arch == null || arch.packageName.isNullOrBlank()) { file.delete(); fail("The downloaded file is not a valid APK (incomplete or corrupted). Please download it again.", "APK download"); return }
        Log.i(TAG, "APK checked: package=${arch.packageName} version=${arch.versionName}")
        if (arch.packageName == act.packageName) { expectedCode = -1L; begin(file); return }   // ECHO's own APK -> ECHO update flow (no server-announced code for a manual download)
        val label = try {
            arch.applicationInfo?.let { ai -> ai.sourceDir = file.path; ai.publicSourceDir = file.path; pm.getApplicationLabel(ai).toString() }
        } catch (e: Exception) { null }
        offerExternal(ExternalApk(file, arch.packageName, label?.takeIf { it.isNotBlank() } ?: arch.packageName, arch.versionName))
    }

    // ---------------- External app flow (any non-ECHO APK) ----------------
    private fun offerExternal(x: ExternalApk) {
        if (act.isFinishing || act.isDestroyed) { toast("${x.label} downloaded. Open ECHO and download it again to install."); return }
        AlertDialog.Builder(act).setTitle("Install ${x.label}?")
            .setMessage("Download finished.\n\nPackage: ${x.pkg}${if (x.version.isNullOrBlank()) "" else "\nVersion: ${x.version}"}\n\nAndroid will show its own install screen where you confirm.")
            .setPositiveButton("Install") { _, _ -> proceedExternal(x) }
            .setNegativeButton("Later") { _, _ -> toast("${x.label} was downloaded but not installed.") }
            .show()
    }

    private fun proceedExternal(x: ExternalApk) {
        if (!x.file.exists()) { fail("The downloaded APK is no longer available. Please download it again.", "APK install"); return }
        if (!act.packageManager.canRequestPackageInstalls()) {
            pendingFile = x.file; pendingExternal = x
            AlertDialog.Builder(act).setTitle("Allow installing apps")
                .setMessage("To install ${x.label}, allow ECHO to install apps: turn on \"Allow from this source\", then come back.")
                .setPositiveButton("Open settings") { _, _ ->
                    try { act.startActivityForResult(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${act.packageName}")), REQ_UNKNOWN_SOURCES) }
                    catch (e: Exception) { pendingFile = null; pendingExternal = null; fail("Could not open the settings screen. Allow installs for ECHO in your phone settings, then download the APK again.", "APK install") }
                }
                .setNegativeButton("Cancel") { _, _ -> pendingFile = null; pendingExternal = null; toast("Not installed. The APK was kept.") }.show()
            return
        }
        installExternal(x)
    }

    private fun installExternal(x: ExternalApk) {
        var sid = -1
        val installer = act.packageManager.packageInstaller
        try {
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(x.pkg) }
            sid = installer.createSession(params)
            externalSessions[sid] = x
            installer.openSession(sid).use { s ->
                x.file.inputStream().use { ins -> s.openWrite("base.apk", 0, x.file.length()).use { out -> ins.copyTo(out); s.fsync(out) } }
                val pi = PendingIntent.getBroadcast(act, sid, Intent(ACTION_RESULT).setPackage(act.packageName),
                    if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_UPDATE_CURRENT)
                s.commit(pi.intentSender)
            }
        } catch (e: Exception) {
            if (sid >= 0) { externalSessions.remove(sid); try { installer.abandonSession(sid) } catch (_: Exception) {} }
            fail("${x.label} could not be installed (${e.javaClass.simpleName}). The APK was kept so you can try again.", "APK install")
        }
    }

    private fun onExternalStatus(i: Intent, sid: Int, x: ExternalApk) {
        val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val detail = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val confirm = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            try { if (confirm != null) act.startActivity(confirm) else fail("Android did not show its install screen. The APK was kept so you can try again.", "APK install") }
            catch (e: Exception) { fail("Android's install screen could not be opened. The APK was kept so you can try again.", "APK install") }
            return
        }
        externalSessions.remove(sid)   // every other status is final for this session
        val t = "APK install"
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> { x.file.delete(); toast("${x.label} is installed.") }
            PackageInstaller.STATUS_FAILURE_ABORTED -> retryDialog(x, "Installation of ${x.label} was cancelled. The APK is still saved, so you can install it now or later.")
            PackageInstaller.STATUS_FAILURE_CONFLICT -> fail("Android refused to install ${x.label}: it conflicts with a version already on your phone (different signature or a newer version). The APK was kept.", t)
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> fail("${x.label} is not compatible with your phone.", t)
            PackageInstaller.STATUS_FAILURE_STORAGE -> fail("Not enough storage space to install ${x.label}. Free some space and try again; the APK was kept.", t)
            PackageInstaller.STATUS_FAILURE_BLOCKED -> fail("The installation of ${x.label} was blocked by your phone or a security app. The APK was kept.", t)
            PackageInstaller.STATUS_FAILURE_INVALID -> { x.file.delete(); fail("Android says this APK is invalid or corrupted. Please download it again.", t) }
            else -> fail("${x.label} could not be installed${if (detail.isNullOrBlank()) "" else " ($detail)"}. The APK was kept so you can try again.", t)
        }
    }

    private fun retryDialog(x: ExternalApk, msg: String) {
        if (act.isFinishing || act.isDestroyed) { toast(msg); return }
        AlertDialog.Builder(act).setTitle("Installation cancelled").setMessage(msg)
            .setPositiveButton("Install again") { _, _ -> proceedExternal(x) }
            .setNegativeButton("Close", null).show()
    }

    // ---------------- 2. Verify (ECHO update only; before Android's installer is ever shown) ----------------
    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Suppress("DEPRECATION")
    private fun signerSet(info: PackageInfo): Set<String>? =
        if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners?.map { sha256(it.toByteArray()) }?.toSet()
        else info.signatures?.map { sha256(it.toByteArray()) }?.toSet()

    @Suppress("DEPRECATION")
    private fun signerHistory(info: PackageInfo): Set<String> =
        if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.signingCertificateHistory?.map { sha256(it.toByteArray()) }?.toSet() ?: emptySet() else emptySet()

    @Suppress("DEPRECATION")
    private fun versionCodeOf(i: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) i.longVersionCode else i.versionCode.toLong()

    /** null = safe to install; otherwise the user-facing reason it must not be offered. */
    private fun verify(file: File): String? {
        val pm = act.packageManager
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val arch = try { pm.getPackageArchiveInfo(file.path, flags) } catch (e: Exception) { null }
            ?: return "The downloaded file is not a valid APK (incomplete or corrupted). Please download it again."
        if (arch.packageName != act.packageName) return "This file is not an ECHO update (package ${arch.packageName}). Nothing was changed."
        val inst = try { pm.getPackageInfo(act.packageName, flags) } catch (e: Exception) { return "The installed ECHO could not be checked. Nothing was changed." }
        val newCode = versionCodeOf(arch); val oldCode = versionCodeOf(inst)
        if (expectedCode > 0 && newCode != expectedCode) return "The downloaded update is not the version the server announced (expected $expectedCode, file has $newCode). It was discarded. Please try again."
        if (newCode <= oldCode) return "You already have this version or a newer one (installed ${inst.versionName}, downloaded ${arch.versionName}). Nothing was changed."
        val a = signerSet(arch)
        val b = signerSet(inst)
        if (a.isNullOrEmpty()) return "The downloaded update is not properly signed. It was not installed."
        if (b.isNullOrEmpty()) return null   // installed signer unreadable: let Android decide
        val same = a == b || b.any { it in signerHistory(arch) }
        if (!same) return "This update is signed with a different key than the ECHO installed on your phone, so Android would refuse it. Nothing was changed and your data is safe. Please contact the ECHO admin."
        return null
    }

    // ---------------- 3. Install (native Update screen) ----------------
    private fun begin(file: File) {
        val err = verify(file)
        if (err != null) { file.delete(); failUpdate(err); return }   // popup (if it started this) shows it with Try again; otherwise the usual dialog
        if (!act.packageManager.canRequestPackageInstalls()) {
            pendingFile = file
            handoffUpdate()   // popup closes; the "allow installs" dialog below takes over
            AlertDialog.Builder(act).setTitle("ECHO update")
                .setMessage("To install the update, allow ECHO to install apps: turn on \"Allow from this source\", then come back.")
                .setPositiveButton("Open settings") { _, _ ->
                    try { act.startActivityForResult(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${act.packageName}")), REQ_UNKNOWN_SOURCES) }
                    catch (e: Exception) { fail("Could not open the settings screen. Allow installs for ECHO in your phone settings, then download the update again.") }
                }
                .setNegativeButton("Cancel") { _, _ -> pendingFile = null }.show()
            return
        }
        install(file)
    }

    fun onSettingsReturn() {
        val f = pendingFile; pendingFile = null
        val x = pendingExternal; pendingExternal = null
        if (f == null) return
        if (x != null) {   // external app flow: resume where it stopped
            if (f.exists() && act.packageManager.canRequestPackageInstalls()) proceedExternal(x)
            else toast("Install permission was not allowed, so ${x.label} was not installed. The APK was kept.")
            return
        }
        if (f.exists() && act.packageManager.canRequestPackageInstalls()) begin(f)
        else toast("Install permission was not allowed, so the update was not installed.")
    }

    private fun install(file: File) {
        try {
            val installer = act.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(act.packageName) }
            val id = installer.createSession(params)
            installer.openSession(id).use { s ->
                file.inputStream().use { ins -> s.openWrite("echo.apk", 0, file.length()).use { out -> ins.copyTo(out); s.fsync(out) } }
                val pi = PendingIntent.getBroadcast(act, id, Intent(ACTION_RESULT).setPackage(act.packageName),
                    if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_UPDATE_CURRENT)
                s.commit(pi.intentSender)
            }
            handoffUpdate()   // Android's own Update screen follows; the popup is done
        } catch (e: Exception) { failUpdate("The update could not be started (${e.javaClass.simpleName}). Nothing was changed.") }
    }

    private fun onInstallStatus(i: Intent) {
        externalSessions[i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)]?.let { onExternalStatus(i, i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1), it); return }   // external app flow
        val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val detail = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        if (status != PackageInstaller.STATUS_PENDING_USER_ACTION && status != PackageInstaller.STATUS_SUCCESS) UpdatePopup.clearCooldown(act)   // cancelled / failed install: offer the update again next launch
        if (status != PackageInstaller.STATUS_PENDING_USER_ACTION && status != PackageInstaller.STATUS_SUCCESS) onInstallFailed?.invoke(if (status == PackageInstaller.STATUS_FAILURE_ABORTED) "Installation was cancelled. The update is still required." else "The installation did not complete. The update is still required.")
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                try { if (confirm != null) act.startActivity(confirm) else fail("Android did not show its install screen.") }
                catch (e: Exception) { fail("Android's install screen could not be opened. Please try the update again.") }
            }
            PackageInstaller.STATUS_SUCCESS -> toast("ECHO is updated.")
            PackageInstaller.STATUS_FAILURE_ABORTED -> toast("Update cancelled. ECHO was not changed.")
            PackageInstaller.STATUS_FAILURE_CONFLICT -> fail("Android refused the update: it conflicts with the installed ECHO (different signature or version). Your data was not touched. Please contact the ECHO admin.")
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> fail("This update is not compatible with your phone.")
            PackageInstaller.STATUS_FAILURE_STORAGE -> fail("Not enough storage space to install the update. Free some space and try again.")
            PackageInstaller.STATUS_FAILURE_BLOCKED -> fail("The installation was blocked by your phone or a security app.")
            PackageInstaller.STATUS_FAILURE_INVALID -> fail("Android says the update file is invalid. Please download it again.")
            else -> fail("The update failed${if (detail.isNullOrBlank()) "" else " ($detail)"}. ECHO was not changed.")
        }
    }
}
