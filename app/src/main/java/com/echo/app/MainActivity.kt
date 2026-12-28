package com.echo.app

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Environment
import android.provider.Settings
import android.content.Context
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import android.widget.*

/** WebView that keeps reporting "visible" while YouTube plays in the background, so the page / YouTube player never pauses itself. */
class BgWebView(c: Context) : WebView(c) {
    @Volatile var keepAlive = false
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(if (keepAlive) View.VISIBLE else visibility)
    }
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, if (keepAlive) View.VISIBLE else visibility)
    }
}

class MainActivity : Activity() {
    companion object {
        const val RECOVERY_MIN_AWAY_MS = 60L * 1000L     // shorter background trips need no health check; NEVER triggers a reload
        @Volatile var instance: MainActivity? = null     // lets the notification Pause reach the live WebView (null = no WebView, command is dropped)
    }
    private var lastPauseAt = 0L
    private lateinit var web: BgWebView
    private lateinit var root: FrameLayout
    private lateinit var setup: ScrollView
    private lateinit var form: LinearLayout
    private lateinit var notice: LinearLayout
    private lateinit var retry: TextView
    private lateinit var status: TextView
    private lateinit var input: EditText
    private lateinit var msg: TextView
    private lateinit var cancel: TextView
    private var pending: ValueCallback<Array<Uri>>? = null
    private lateinit var updater: ApkUpdater
    private lateinit var updatePopup: UpdatePopup
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("echo", MODE_PRIVATE) }
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun box(c: String) = GradientDrawable().apply { setColor(Color.parseColor(c)); cornerRadius = dp(14).toFloat() }
    private fun tv(t: String, sp: Float, c: String, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = sp; setTextColor(Color.parseColor(c)); gravity = Gravity.CENTER
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }
    private fun btn(t: String, bg: String, fg: String, w: Float) = Button(this).apply {
        text = t; isAllCaps = false; setTextColor(Color.parseColor(fg)); background = box(bg)
        layoutParams = LinearLayout.LayoutParams(0, dp(52), w).apply { setMargins(dp(4), 0, dp(4), 0) }
    }
    private fun clip() = getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)
        ?.text?.toString()?.trim()?.takeIf { it.startsWith("http") }

    inner class Bridge {
        @JavascriptInterface fun notify(title: String, body: String) = Notifier.show(this@MainActivity, title, body)
        @JavascriptInterface fun reload() { main.post { safeReload() } }
        // Result of the on-return health probe (see probeJs / smartRecover). ECHO origin only; stale probes are ignored by token.
        @JavascriptInterface fun probeResult(token: Int, status: Int) { main.post { if (::web.isInitialized && sameSite(web.url)) onProbeResult(token, status) } }
        // Radio state pushed by the page's own Radio box (see radioJs). This is the ONLY source of the notification / MediaSession play state.
        @JavascriptInterface fun wantsLevels(): Boolean = RadioWidget.wantsLevels(this@MainActivity)
        @JavascriptInterface fun radioLevels(csv: String) = RadioWidget.onPageLevels(csv)
        @JavascriptInterface fun radioState(state: String?, active: Boolean, track: String?) {
            main.post {
                if (isFinishing || isDestroyed || !::web.isInitialized || !sameSite(web.url)) return@post   // ECHO origin only
                val st = if (state == "playing" || state == "buffering") state else "paused"
                val t = track?.trim()?.takeIf { it.isNotEmpty() && it != "null" }?.take(120)
                if (EchoService.radioState == st && EchoService.radioActive == active && EchoService.radioTrack == t) return@post
                EchoService.radioState = st; EchoService.radioActive = active; EchoService.radioTrack = t
                EchoService.instance?.refresh()
            }
        }
        // Installed versionCode, read by the page for the one-time server migration popup (completion = this number reaching the server's target).
        @JavascriptInterface fun getVersionCode(): Long = UpdateCheck.installedVersionCode(this@MainActivity) ?: 0L
        // Hidden gesture (pull-to-refresh held for 8 s, see pullJs): opens APP ICON SETTINGS. ECHO origin only.
        @JavascriptInterface fun openIconSettings() {
            main.post {
                if (!isFinishing && !isDestroyed && sameSite(web.url))
                    try { this@MainActivity.startActivity(Intent(this@MainActivity, IconSettingsActivity::class.java)) } catch (e: Exception) {}
            }
        }   // pull-to-refresh -> same guarded reload as the return refresh
        // Website Profile > Settings > APP SETTINGS: opens the native APP SETTINGS screen. ECHO origin only.
        @JavascriptInterface fun openAppSettings() {
            main.post {
                if (!isFinishing && !isDestroyed && sameSite(web.url))
                    try { this@MainActivity.startActivity(Intent(this@MainActivity, AppSettingsActivity::class.java)) } catch (e: Exception) {}
            }
        }
        // Backup ZIP (and any blob:/data: download): the page hands the bytes over in chunks (see BlobDownload). One-time token per download.
        @JavascriptInterface fun dlBegin(t: String, name: String?, mime: String?, size: Long): Boolean = blobDl.begin(t, name, mime, size)
        @JavascriptInterface fun dlChunk(t: String, b64: String): Boolean = blobDl.chunk(t, b64)
        @JavascriptInterface fun dlEnd(t: String) = blobDl.end(t)
        @JavascriptInterface fun dlFail(t: String, why: String?) = blobDl.fail(t, why ?: "unknown error")
    }

    // ================= Camera (ECHOSNAP) + Microphone (Walkie-Talkie, Radio Live Talking) for the page =================
    private val pendingWebPerms = ArrayList<PermissionRequest>()

    private fun androidPermFor(res: String): String? = when (res) {
        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> Manifest.permission.RECORD_AUDIO
        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> Manifest.permission.CAMERA
        else -> null
    }
    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** Grants camera / microphone capture only to the ECHO origin over https, and only when nothing but camera/mic capture is requested
     *  (no protected media or MIDI). The Android prompt appears the first time the page really asks; permission is re-checked on every request,
     *  so a permission changed later in system settings is always respected. */
    private fun handleWebPermission(req: PermissionRequest) {
        val origin = req.origin
        val trusted = !isFinishing && !isDestroyed && origin != null && origin.scheme == "https" &&
            sameSite(origin.toString()) && sameSite(web.url)
        val onlyMedia = req.resources.isNotEmpty() && req.resources.all { androidPermFor(it) != null }
        if (!trusted || !onlyMedia) { req.deny(); return }
        val missing = req.resources.mapNotNull { androidPermFor(it) }.distinct().filter { !granted(it) }
        if (missing.isEmpty()) { req.grant(req.resources); return }
        val first = pendingWebPerms.isEmpty()
        pendingWebPerms.add(req)
        if (first) requestPermissions(missing.toTypedArray(), 3)   // later requests just wait for this one answer
    }

    private fun permLabel(p: String) = when (p) {
        Manifest.permission.CAMERA -> "Camera"
        Manifest.permission.RECORD_AUDIO -> "Microphone"
        else -> "Location"
    }
    private fun permWhy(p: String) = when (p) {
        Manifest.permission.CAMERA -> "ECHOSNAP needs the camera to take Story photos."
        Manifest.permission.RECORD_AUDIO -> "Walkie-Talkie and Live Talking need the microphone."
        else -> "Shadow Hunt needs your location to work."
    }

    /** One denial message for every kind of permission: explains why it is needed; if Android will not ask again, offers the app settings. */
    private fun permissionDenied(perms: List<String>) {
        if (isFinishing || isDestroyed || perms.isEmpty()) return
        val why = perms.map { permWhy(it) }.distinct().joinToString(" ")
        val blocked = perms.any { !shouldShowRequestPermissionRationale(it) }
        if (blocked) {
            val where = perms.map { permLabel(it) }.distinct().joinToString(" / ")
            AlertDialog.Builder(this)
                .setMessage("$why It is blocked right now. Turn it on in the app settings under Permissions > $where.")
                .setPositiveButton("Open settings") { _, _ ->
                    try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) } catch (e: Exception) {}
                }
                .setNegativeButton("Not now", null).show()
        } else toast("${perms.map { permLabel(it) }.distinct().joinToString(" / ")} permission denied. $why")
    }

    // ================= Location (Shadow Hunt) =================
    private class GeoReq(val origin: String, val cb: GeolocationPermissions.Callback)
    private val pendingGeo = ArrayList<GeoReq>()
    private val locPerms: Array<String> get() =
        if (AppConfig.SHADOW_HUNT_PRECISE_LOCATION) arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        else arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION)
    // On Android 12+ the user may grant only approximate even when precise was asked: that still counts as allowed.
    private fun locationGranted() = granted(Manifest.permission.ACCESS_COARSE_LOCATION) ||
        (AppConfig.SHADOW_HUNT_PRECISE_LOCATION && granted(Manifest.permission.ACCESS_FINE_LOCATION))

    private fun handleGeo(origin: String, cb: GeolocationPermissions.Callback) {
        val uri = try { Uri.parse(origin) } catch (e: Exception) { null }
        val trusted = !isFinishing && !isDestroyed && uri?.scheme == "https" && sameSite(origin) && sameSite(web.url)
        if (!trusted) { cb.invoke(origin, false, false); return }
        if (locationGranted()) { cb.invoke(origin, true, false); warnIfLocationOff(); return }   // retain=false: re-checked on every request
        val first = pendingGeo.isEmpty()
        pendingGeo.add(GeoReq(origin, cb))
        if (first) requestPermissions(locPerms, 5)
    }

    private fun warnIfLocationOff() {
        val on = try {
            val lm = getSystemService(LocationManager::class.java)
            if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (e: Exception) { true }
        if (on || isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setMessage("Location is turned off on this device. Shadow Hunt needs it to work.")
            .setPositiveButton("Open settings") { _, _ -> try { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) } catch (e: Exception) {} }
            .setNegativeButton("Not now", null).show()
    }

    private fun toast(m: String) { Toast.makeText(this, m, Toast.LENGTH_LONG).show() }

    // ================= Downloads =================
    // The system DownloadManager saves into the public Downloads folder: scoped-storage compliant and needs NO storage permission on Android 10+.
    // Only Android 8-9 (API 26-28) needs WRITE_EXTERNAL_STORAGE, asked at the moment of the first download.
    private class Dl(val url: String, val ua: String?, val cd: String?, val mime: String?, val referer: String?)
    private var pendingDl: Dl? = null
    private lateinit var homeBtn: EchoHomeButton   // floating ECHO button: visible only while the WebView is on a site other than ECHO's own
    private fun updateHomeBtn(url: String?) {
        if (!::homeBtn.isInitialized) return
        val u = try { Uri.parse(url) } catch (e: Exception) { null }
        val external = u != null && (u.scheme == "http" || u.scheme == "https") && !u.host.isNullOrEmpty() && !sameSite(url)
        homeBtn.setVisible(external && setup.visibility != View.VISIBLE && !(::updatePopup.isInitialized && updatePopup.isBlocking))
    }
    private fun goEchoHome() { homeBtn.setVisible(false); clearHistoryOnFinish = false; loadConfigured(AppConfig.SITE_URL) }
    private lateinit var dlOverlay: DownloadOverlay   // in-app progress cards, created in onCreate before any page (and so any download) exists
    private val blobDl by lazy { BlobDownload(applicationContext, say = { m -> main.post { toast(m) } }, apkTarget = { n, s -> updater.reserveApkFile(n, s) }, onApk = { f -> updater.onApkReady(f) }, ui = dlOverlay) }
    private val dlIds = HashSet<Long>()
    /** Feeds the progress cards of DownloadManager downloads (main thread, every 400 ms while any is running); also reports their final state. */
    private val dlPoll = object : Runnable {
        override fun run() {
            if (dlIds.isEmpty()) return
            val finished = ArrayList<Long>(); val seen = HashSet<Long>()
            try {
                getSystemService(DownloadManager::class.java).query(DownloadManager.Query().setFilterById(*dlIds.toLongArray()))?.use { c ->
                    val iId = c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID); val iSt = c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                    val iDone = c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR); val iTot = c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                    while (c.moveToNext()) {
                        val id = c.getLong(iId); seen.add(id)
                        when (val st = c.getInt(iSt)) {
                            DownloadManager.STATUS_SUCCESSFUL, DownloadManager.STATUS_FAILED -> finished.add(id)
                            else -> dlOverlay.progress("d$id", c.getLong(iDone), c.getLong(iTot), if (st == DownloadManager.STATUS_PAUSED || st == DownloadManager.STATUS_PENDING) "Waiting for connection" else null)
                        }
                    }
                }
            } catch (e: Exception) {}
            finished.forEach { if (dlIds.remove(it)) reportDownload(it) }
            dlIds.toList().filter { it !in seen }.forEach { dlIds.remove(it); dlOverlay.dismiss("d$it") }   // removed from the system Downloads list
            if (dlIds.isNotEmpty() && !isFinishing && !isDestroyed) main.postDelayed(this, 400)
        }
    }
    private val dlDone = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            val id = i?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: -1L
            if (id >= 0 && dlIds.remove(id)) reportDownload(id)   // only downloads this app started
        }
    }

    private fun startDownload(url: String, ua: String?, cd: String?, mime: String?) {
        val scheme = try { Uri.parse(url).scheme?.lowercase() } catch (e: Exception) { null }
        if (scheme != "http" && scheme != "https" && scheme != "blob" && scheme != "data") { toast("This kind of download link is not supported."); return }
        // Any APK is handled by ApkUpdater: after download its package decides ECHO update (own package) vs installing another app
        val fileName = URLUtil.guessFileName(url, cd, mime)
        if (mime?.lowercase()?.contains("vnd.android.package-archive") == true || fileName.lowercase().endsWith(".apk")) {
            // blob:/data: bytes exist only inside the page (DownloadManager cannot fetch them): the page streams them into a private APK file instead
            if (scheme == "blob" || scheme == "data") { startBlob(Dl(url, ua, cd, mime ?: "application/vnd.android.package-archive", null)); return }
            updater.download(url, ua, web.url?.takeIf { sameSite(url) }, fileName); return   // http/https: Referer only for the ECHO host
        }
        val d = Dl(url, ua, cd, mime, web.url?.takeIf { sameSite(url) })   // Referer only for the ECHO host
        if (Build.VERSION.SDK_INT <= 28 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendingDl = d
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 4)
            return
        }
        enqueue(d)
    }

    private fun cleanName(n: String): String =
        n.map { if (it.isISOControl() || "\\/:*?\"<>|".indexOf(it) >= 0) '_' else it }.joinToString("").trim().ifEmpty { "echo-download" }

    /** blob:/data: URLs exist only inside the page, DownloadManager cannot fetch them: the page streams the bytes to BlobDownload. */
    private fun startBlob(d: Dl) {
        if (isFinishing || isDestroyed || !sameSite(web.url)) { android.util.Log.w("EchoApk", "blob/data download refused: page is not the ECHO site"); toast("This download can only be started from an ECHO page."); return }
        web.evaluateJavascript(blobDl.script(d.url, cleanName(URLUtil.guessFileName(d.url, d.cd, d.mime)), d.mime), null)
    }

    private fun enqueue(d: Dl) {
        if (d.url.startsWith("blob:", true) || d.url.startsWith("data:", true)) { startBlob(d); return }
        try {
            var mime = d.mime?.substringBefore(';')?.trim()?.lowercase()
            val name = cleanName(URLUtil.guessFileName(d.url, d.cd, mime))
            if (mime.isNullOrEmpty() || mime == "application/octet-stream") {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())?.let { mime = it }
            }
            val req = DownloadManager.Request(Uri.parse(d.url))
            CookieManager.getInstance().getCookie(d.url)?.let { req.addRequestHeader("Cookie", it) }   // the login session; cookies of THAT url's host only
            d.ua?.takeIf { it.isNotBlank() }?.let { req.addRequestHeader("User-Agent", it) }
            d.referer?.let { req.addRequestHeader("Referer", it) }
            mime?.takeIf { it.isNotEmpty() }?.let { req.setMimeType(it) }
            req.setTitle(name)
            req.setDescription("ECHO")
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            val id = getSystemService(DownloadManager::class.java).enqueue(req)
            dlIds.add(id)
            dlOverlay.start("d$id", name, -1L)
            main.removeCallbacks(dlPoll); main.post(dlPoll)
        } catch (e: Exception) { toast("Download could not start.") }
    }

    /** Cancel on one progress card: stops only that download. Keys: "b<id>" blob/data (BlobDownload), "d<id>" page download, "a<id>" APK (ApkUpdater). */
    private fun cancelDownload(key: String) {
        val id = key.substring(1).toLongOrNull() ?: return
        when (key.firstOrNull()) {
            'b' -> blobDl.cancel(key)
            'd' -> {
                dlIds.remove(id)   // before the system call, so a late "finished" report is not shown for a cancelled download
                try { getSystemService(DownloadManager::class.java).remove(id) } catch (e: Exception) { android.util.Log.w("EchoDl", "could not cancel download $id", e) }
            }
            'a' -> updater.cancelApkDownload(id)
        }
    }

    private fun reasonText(code: Int): String = when (code) {
        401, 403 -> "access denied, please log in again"
        404 -> "file not found"
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "not enough storage space"
        DownloadManager.ERROR_DEVICE_NOT_FOUND -> "storage not available"
        DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "file already exists"
        DownloadManager.ERROR_HTTP_DATA_ERROR, DownloadManager.ERROR_CANNOT_RESUME, DownloadManager.ERROR_UNKNOWN -> "connection problem, try again"
        in 400..599 -> "server error $code"
        else -> "error $code"
    }

    private fun reportDownload(id: Long) {
        try {
            getSystemService(DownloadManager::class.java).query(DownloadManager.Query().setFilterById(id))?.use { c ->
                if (!c.moveToFirst()) { dlOverlay.dismiss("d$id"); return }
                val title = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)) ?: "file"
                if (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) == DownloadManager.STATUS_SUCCESSFUL) {
                    val dm = getSystemService(DownloadManager::class.java)
                    DownloadLog.add(this, title, try { dm.getMimeTypeForDownloadedFile(id) } catch (e: Exception) { null }, c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)), try { dm.getUriForDownloadedFile(id)?.toString() } catch (e: Exception) { null })   // history shown in APP SETTINGS > DOWNLOADS
                    dlOverlay.success("d$id", title, "Saved to Downloads", c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)))
                }
                else dlOverlay.failure("d$id", title, reasonText(c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))))
            }
        } catch (e: Exception) {}
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        val answered = res.isNotEmpty()
        val ok = answered && res[0] == PackageManager.PERMISSION_GRANTED
        when (code) {
            3 -> {   // camera / microphone: answer every waiting WebRTC request
                val asked = perms.toSet()
                val list = pendingWebPerms.toList(); pendingWebPerms.clear()
                val siteOk = ::web.isInitialized && sameSite(web.url)
                val again = ArrayList<PermissionRequest>()
                list.forEach { r ->
                    try {
                        val need = r.resources.mapNotNull { androidPermFor(it) }
                        if (answered && need.any { !granted(it) && it !in asked }) { again.add(r); return@forEach }   // needs a permission not asked yet
                        val allowed = if (siteOk) r.resources.filter { androidPermFor(it)?.let { p -> granted(p) } == true }.toTypedArray() else emptyArray()
                        if (allowed.isNotEmpty()) r.grant(allowed) else r.deny()
                    } catch (e: Exception) {}
                }
                if (answered && list.isNotEmpty()) permissionDenied(perms.filter { !granted(it) })
                if (again.isNotEmpty()) {
                    pendingWebPerms.addAll(again)
                    val m = again.flatMap { r -> r.resources.mapNotNull { androidPermFor(it) } }.distinct().filter { !granted(it) }
                    if (m.isNotEmpty()) requestPermissions(m.toTypedArray(), 3) else handleAgain()
                }
            }
            5 -> {   // location (Shadow Hunt)
                val list = pendingGeo.toList(); pendingGeo.clear()
                val allow = locationGranted() && ::web.isInitialized && sameSite(web.url)
                list.forEach { try { it.cb.invoke(it.origin, allow, false) } catch (e: Exception) {} }
                if (answered && list.isNotEmpty()) { if (allow) warnIfLocationOff() else if (!locationGranted()) permissionDenied(perms.toList()) }
            }
            4 -> {   // storage, Android 8-9 only
                val d = pendingDl; pendingDl = null
                if (d != null) { if (ok) enqueue(d) else toast("Storage permission is needed to save downloads on this Android version.") }
            }
        }
    }

    private fun handleAgain() {   // pending requests whose permissions were all granted meanwhile
        val list = pendingWebPerms.toList(); pendingWebPerms.clear()
        list.forEach { try { handleWebPermission(it) } catch (e: Exception) {} }
    }

    /** Notification Mute/Unmute -> existing page Radio player. Volume only: no pause/stop, no reload, no new WebView, no native player. Main thread. */
    fun toggleMuteFromNotification() {
        if (isFinishing || isDestroyed || !::web.isInitialized) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastPauseAt < 800) return                 // duplicate taps / commands
        if (!sameSite(web.url)) return                      // only ever talk to the ECHO origin
        lastPauseAt = now
        EchoService.muted = !EchoService.muted
        applyMute()
        EchoService.instance?.let { it.refresh() }
    }

    /** Notification / lock screen / media panel Play-Pause -> the existing page Radio player (its own Play/Pause button). No native player, no reload.
     *  The command is idempotent in the page (Play only if not listening, Pause only if listening); the real resulting state comes back through Bridge.radioState. Main thread. */
    private var lastRadioCmd = ""
    private var lastRadioCmdAt = 0L
    fun radioCommand(cmd: String) {
        if (isFinishing || isDestroyed || !::web.isInitialized) return     // WebView unavailable: drop safely
        if (cmd != "play" && cmd != "pause") return
        if (!sameSite(web.url)) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (cmd == lastRadioCmd && now - lastRadioCmdAt < 500) return        // duplicate delivery of the same command
        lastRadioCmd = cmd; lastRadioCmdAt = now
        try { web.evaluateJavascript("(function(){try{return window.__echoRadioCmd?window.__echoRadioCmd('$cmd'):'nohook'}catch(e){return 'err'}})()", null) } catch (e: Exception) {}
    }

    /** Asks the page to report its Radio state right now (app return); a missing hook is simply skipped. */
    private fun pushRadioState() {
        if (!::web.isInitialized) return
        try { web.evaluateJavascript("(function(){try{window.__echoRadioPush&&window.__echoRadioPush()}catch(e){}})()", null) } catch (e: Exception) {}
    }

    /** Page-side hook. It only READS the existing Radio box (section.radio in #radio-dock: radioInfo / radioSub / radioToggle, i.e. the same Play/Pause button the user presses)
     *  and reports changes through EchoAndroid.radioState. Event driven (radioSub fires on every state change) plus a 3 s identity/consistency check, so it can never stay out of sync. */
    private val radioJs = """(function(){try{var w=window;
if(w.__echoMc)return 'already'; w.__echoMc=1;
var box=null,unsub=null,last='',lastAt=0;
function find(){return document.querySelector('#radio-dock > .radio')}
function report(force){try{
var b=w.EchoAndroid; if(!b||typeof b.radioState!=='function')return;
var i=(box&&box.isConnected&&box.radioInfo)?box.radioInfo():null;
var active=!!(i&&(i.canPlay||i.listening));
var ps=(i&&i.listening)?(i.pstate==='playing'?'playing':(i.pstate==='buffering'?'buffering':'paused')):'paused';
var tr=(i&&i.st&&i.st.current_track)?String(i.st.current_track):'';
var k=ps+'|'+active+'|'+tr,now=Date.now();
if(!force&&k===last&&now-lastAt<15000)return;
last=k;lastAt=now;b.radioState(ps,active,tr)}catch(e){}}
function bind(){var b=find(); if(b===box)return;
if(unsub){try{unsub()}catch(e){} unsub=null}
box=b; if(box&&box.radioSub){try{unsub=box.radioSub(function(){report(false)})}catch(e){}}
report(true)}
w.__echoRadioPush=function(){bind();report(true)};
w.__echoRadioCmd=function(c){bind();
var i=(box&&box.radioInfo)?box.radioInfo():null; if(!i)return 'norad';
if(c==='play'){if(!i.listening&&i.canPlay){box.radioToggle();return 'play'} return 'noop'}
if(c==='pause'){if(i.listening){box.radioToggle();return 'pause'} return 'noop'}
return 'bad'};
setInterval(function(){bind();report(false)},3000);
setInterval(function(){try{
var b=w.EchoAndroid; if(!w.__echoLevels||!b||!b.wantsLevels||!b.wantsLevels())return;
var l=w.__echoLevels(); if(l)b.radioLevels(l)
}catch(e){}},100);
bind(); return 'ok'}catch(e){return 'err'}})()"""

    /** Pushes the current mute state into the page. Uses element.muted / YouTube mute, so the user's own volume is never changed
     *  and unmuting restores exactly the previous volume. Re-applied on page load, app return and (while muted) every 1.5 s so new tracks stay muted. */
    private fun applyMute() {
        if (!::web.isInitialized) return
        try { web.evaluateJavascript("($muteJs)(${EchoService.muted})", null) } catch (e: Exception) {}
    }

    private val muteJs = """function(m){try{var w=window;w.__echoMuted=m;
function ap(){var x=w.__echoMuted;
document.querySelectorAll('audio,video').forEach(function(e){if(e.muted!==x)e.muted=x});
document.querySelectorAll('iframe').forEach(function(f){try{f.contentWindow.postMessage(JSON.stringify({event:'command',func:x?'mute':'unMute',args:[]}),'*')}catch(e){}})}
if(!w.__echoMuteHook){w.__echoMuteHook=1;
document.addEventListener('play',function(e){if(w.__echoMuted&&e.target&&e.target.muted===false)e.target.muted=true},true);
setInterval(function(){if(w.__echoMuted)ap()},1500)}
if(m||w.__echoWasMuted)ap(); w.__echoWasMuted=m; return 'ok'}catch(e){return 'err'}}"""

    // ---- URL load / recovery. The configured URL always wins over WebView history / HTTP cache. Cookies, storage and prefs are never wiped. ----
    private val channelUrl = "https://whatsapp.com/channel/0029VbCwEJ5HgZWeuEOImK03"
    private val maxRetries = 2           // 1 try + 2 retries, then the LINK CHANGED screen: never an endless loop
    private var failCount = 0
    private var recovering = false       // a retry is scheduled / loading after a failure
    private var loadFailed = false       // the current main-frame load failed (its onPageFinished is just the error page)
    private var clearHistoryOnFinish = false
    private var setupFailMode = false
    private var retryTarget: String? = null
    private val retryRun = Runnable { loadConfigured(retryTarget) }
    private val timeoutRun = Runnable { loadFailed = true; web.stopLoading(); onMainFrameFailed(null) }

    // ================= Notification taps =================
    // A tapped alert carries a site-relative route (NotifRoute). It waits here until an ECHO page is loaded, then is applied inside the existing WebView.
    private var pendingRoute: String? = null
    private var pageReady = false        // an ECHO page finished loading in the current WebView
    private var lastNotifNid = 0L
    private var lastNotifAt = 0L
    private fun siteBase(): String? = try { Uri.parse(prefs.getString("url", null)).let { if (it.scheme == null || it.authority == null) null else "${it.scheme}://${it.authority}" } } catch (e: Exception) { null }

    /** Reads a notification tap out of an Intent exactly once. Returns the validated route, or null (not a tap, replayed, or not an ECHO destination). */
    private fun takeNotifRoute(i: Intent?): String? {
        if (i == null || i.action != NotifRoute.ACTION_OPEN) return null
        val route = NotifRoute.safe(i.getStringExtra(NotifRoute.EXTRA_ROUTE)); val nid = i.getLongExtra(NotifRoute.EXTRA_NID, 0L)
        i.removeExtra(NotifRoute.EXTRA_ROUTE); i.action = null                                   // consumed: a recreated Activity never sees it again
        if (i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null             // reopened from Recents: not a new tap
        val now = android.os.SystemClock.elapsedRealtime()
        if (nid != 0L && nid == lastNotifNid && now - lastNotifAt < 2000) return null            // the same tap delivered twice
        lastNotifNid = nid; lastNotifAt = now
        return route
    }

    /** Opens the queued destination as soon as it is safe: in-page for hash routes (no reload), a normal same-site load only when the route is another page. */
    private fun applyPendingRoute() {
        val route = pendingRoute ?: return
        if (!::web.isInitialized || !pageReady || setup.visibility == View.VISIBLE || recovering || loadFailed) return   // stays queued until ECHO is really on screen
        val base = siteBase() ?: return
        val cur = try { Uri.parse(web.url) } catch (e: Exception) { null }
        if (cur == null || !sameSite(web.url)) return
        pendingRoute = null
        if (route.startsWith("#")) {
            val onApp = cur.path.isNullOrEmpty() || cur.path == "/" || cur.path == "/index.html"
            if (!onApp) { loadConfigured(NotifRoute.url(base, route)); return }                  // e.g. on the Walkie page: go back to the app at that route
            if ("#" + (cur.encodedFragment ?: "") == route) return                               // already there
            try { web.evaluateJavascript("(function(){try{location.hash=" + org.json.JSONObject.quote(route) + "}catch(e){}})()", null) } catch (e: Exception) {}
        } else {
            val q = cur.encodedQuery?.let { "?$it" } ?: ""
            if ((cur.path ?: "") + q == route) return
            loadConfigured(NotifRoute.url(base, route))
        }
    }

    private fun hostOf(u: String?): String? = try { Uri.parse(u).host } catch (e: Exception) { null }
    private fun sameSite(u: String?): Boolean { val h = hostOf(u); return h != null && h == hostOf(prefs.getString("url", null)) }

    /** Loads the configured URL (or a same-site target) bypassing the HTTP cache for the document itself. */
    private fun loadConfigured(url: String? = null) {
        val u = url ?: prefs.getString("url", null) ?: return
        reloading = true; reloadAt = android.os.SystemClock.elapsedRealtime()
        web.loadUrl(u, mapOf("Cache-Control" to "no-cache"))
    }

    private fun onMainFrameFailed(failUrl: String?) {
        main.removeCallbacks(timeoutRun); reloading = false
        if (setupFailMode) return
        failCount++
        web.visibility = View.INVISIBLE
        if (failCount <= maxRetries) {
            recovering = true; status.visibility = View.VISIBLE
            retryTarget = failUrl?.takeIf { sameSite(it) }
            main.removeCallbacks(retryRun); main.postDelayed(retryRun, 2000L * failCount)
        } else {
            failCount = 0
            if (online()) showSetup("Server paoa jachche na.\nServer chalu ache? Kichukkhon pore abar chesta korun.", true)
            else showSetup("Internet connection nei.\nConnection check kore Retry chapun.", false, true)   // offline is not "link changed"
        }
    }

    private fun online(): Boolean = try {
        val cm = getSystemService(ConnectivityManager::class.java)
        cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (e: Exception) { true }

    private fun retryNow() {
        failCount = 0; setupFailMode = false; recovering = true
        setup.visibility = View.GONE; status.visibility = View.VISIBLE; web.visibility = View.INVISIBLE
        loadConfigured()
    }

    /** Keep the login when the temporary tunnel host changes: copy cookie values between two trycloudflare hosts only. */
    private fun migrateCookies(from: String?, to: String) {
        val a = hostOf(from); val b = hostOf(to)
        if (a == null || b == null || a == b || !a.endsWith(".trycloudflare.com") || !b.endsWith(".trycloudflare.com")) return
        try {
            val cm = CookieManager.getInstance()
            cm.getCookie(from)?.split(";")?.forEach { kv -> if (kv.contains("=")) cm.setCookie(to, kv.trim() + "; Path=/") }
            cm.flush()
        } catch (e: Exception) {}
    }

    // ---- ONE guarded full-page reload: pull-to-refresh, the page's own EchoAndroid.reload(), and the smart-recovery last resort ----
    private var reloading = false
    private var reloadAt = 0L
    private var leftAt = 0L              // set in onStop, consumed once in onStart: decides only whether a lightweight health probe runs (never a reload)

    // ---- Smart recovery on return from background. A healthy WebView is left completely alone (Radio keeps its state). ----
    private var probeToken = 0
    private var probeTries = 0
    private var probeWasDown = false     // an earlier probe of this return failed: tell the page its network is back once it answers
    private val probeTimeoutRun = Runnable { onProbeResult(probeToken, -2) }
    private val probeRetryRun = Runnable { smartRecover(true) }
    // Same-origin no-store GET of the server's own tiny /healthz (unauthenticated, one SELECT 1) with an 8 s abort; reports the HTTP status (or -1 = network error / timeout) through the bridge. No DOM, cookie or player is touched.
    private val probeJs = """function(t){try{var c=new AbortController(),k=setTimeout(function(){c.abort()},8000);
fetch(location.origin+'/healthz',{cache:'no-store',credentials:'same-origin',signal:c.signal})
.then(function(r){clearTimeout(k);EchoAndroid.probeResult(t,r.status)},function(){clearTimeout(k);EchoAndroid.probeResult(t,-1)})}catch(e){try{EchoAndroid.probeResult(t,-1)}catch(x){}}}"""

    private fun smartRecover(isRetry: Boolean = false) {
        if (!::web.isInitialized || setup.visibility == View.VISIBLE || recovering || reloading || !sameSite(web.url)) return
        if (!isRetry) { probeTries = 0; probeWasDown = false }
        main.removeCallbacks(probeRetryRun); main.removeCallbacks(probeTimeoutRun)
        val t = ++probeToken
        // JS must answer within 15 s (covers the 8 s fetch abort); silence = hung page, handled in onProbeResult as status -2.
        main.postDelayed(probeTimeoutRun, 15000)
        try { web.evaluateJavascript("($probeJs)($t)", null) } catch (e: Exception) { onProbeResult(t, -2) }
    }

    private fun onProbeResult(token: Int, status: Int) {
        if (token != probeToken || isFinishing || isDestroyed || !::web.isInitialized) return   // superseded / stale
        main.removeCallbacks(probeTimeoutRun)
        if (status in 200..499 && status != 408 && status != 429) {
            // Server reachable. Session expiry is left to the page's own api() 401 handling (it drops to the login view); nothing is reloaded.
            if (probeWasDown) {
                probeWasDown = false
                // Network came back after we saw it down: fire the standard event the page's own reconnect logic (SSE, polling) listens to.
                try { web.evaluateJavascript("(function(){try{window.dispatchEvent(new Event('online'))}catch(e){}})()", null) } catch (e: Exception) {}
            }
            return
        }
        if (status == -2) {
            // The page's JS did not answer at all: genuinely hung. Last resort = the existing guarded reload.
            if (++probeTries >= 2) { probeTries = 0; safeReload() } else main.postDelayed(probeRetryRun, 3000)
            return
        }
        // Recoverable: network error / timeout / gateway 5xx. Retry the probe with backoff; never reload for this.
        probeWasDown = true
        if (++probeTries <= 4) main.postDelayed(probeRetryRun, 2000L * probeTries)
    }

    private fun safeReload() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (setup.visibility == View.VISIBLE || prefs.getString("url", null) == null || recovering) return
        if (web.url == null) { loadConfigured(); return }
        if (reloading && now - reloadAt < 10000) return   // reload already in flight
        if (now - reloadAt < 3000) return                  // debounce: never a reload loop
        reloading = true; reloadAt = now
        web.reload()
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        instance = this
        updater = ApkUpdater(this); updater.register()
        updatePopup = UpdatePopup(this, updater)
        var webBeforeGate = View.VISIBLE
        updatePopup.onGate = { on ->   // mandatory update gate: ECHO content is not usable behind it; the previous visibility comes back when it lifts
            if (on) { if (web.visibility != View.INVISIBLE) webBeforeGate = web.visibility; web.visibility = View.INVISIBLE } else web.visibility = webBeforeGate
            updateHomeBtn(if (on) null else web.url)
        }
        // Permanent site: the default URL on every launch. A stale/temporary URL (and its saved cookie) is replaced.
        val staleUrl = prefs.getString("url", null) != AppConfig.SITE_URL
        prefs.edit().apply { if (staleUrl) remove("cookie"); putString("url", AppConfig.SITE_URL) }.apply()
        EchoService.muted = false   // a fresh WebView always starts unmuted
        val dlFilter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(dlDone, dlFilter, Context.RECEIVER_EXPORTED) else registerReceiver(dlDone, dlFilter)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        startForegroundService(Intent(this, EchoService::class.java))
        PushSync.register(this)   // launch: make sure the server knows this phone's FCM token (background thread, no-op when already done)

        root = FrameLayout(this)
        web = newWeb()
        if (staleUrl) web.clearCache(true)   // HTTP cache only; cookies / storage stay
        CookieManager.getInstance().setAcceptCookie(true)

        msg = tv("", 13f, "#FF6B6B").apply { setPadding(0, 0, 0, dp(16)) }
        input = EditText(this).apply {
            hint = AppConfig.SITE_URL; setHintTextColor(Color.GRAY); setTextColor(Color.WHITE)
            setSingleLine(); background = box("#1A1A1A"); setPadding(dp(16), dp(14), dp(16), dp(14))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val paste = btn("Paste", "#1A1A1A", "#FFFFFF", 1f).apply { setOnClickListener { clip()?.let { input.setText(it) } } }
        val go = btn("Connect", "#F2F2F2", "#0B0B0B", 2f).apply { setOnClickListener { connect() } }
        cancel = tv("Cancel", 14f, "#888888").apply { setPadding(0, dp(24), 0, 0); setOnClickListener { setup.visibility = View.GONE } }
        val follow = "Please follow the ECHO WhatsApp Channel for updates, or contact us on WhatsApp at 01878624912."
        val followText = SpannableString(follow).apply {
            val i = follow.indexOf("ECHO")   // only the word ECHO is the link
            setSpan(object : ClickableSpan() {
                override fun onClick(w: View) { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(channelUrl))) } catch (e: Exception) {} }
                override fun updateDrawState(ds: TextPaint) { ds.color = Color.parseColor("#6CB6FF"); ds.isUnderlineText = true }
            }, i, i + 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        fun left(t: CharSequence, sp: Float, c: String, bold: Boolean, pb: Int) = tv("", sp, c, bold).apply {
            text = t; gravity = Gravity.START; setPadding(0, 0, 0, dp(pb)); layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        notice = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE; setPadding(0, 0, 0, dp(24))
            addView(left("CAN'T REACH ECHO", 24f, "#FF6B6B", true, 14))
            addView(left("The ECHO server could not be reached. Please check your connection and tap Retry in a moment.", 14f, "#CCCCCC", false, 14))
            addView(left(followText, 14f, "#CCCCCC", false, 0).apply { movementMethod = LinkMovementMethod.getInstance(); highlightColor = Color.TRANSPARENT })
        }
        retry = tv("Retry", 16f, "#F2F2F2", true).apply { setPadding(0, dp(20), 0, 0); setOnClickListener { retryNow() } }
        form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
            addView(notice, LinearLayout.LayoutParams(-1, -2))
            addView(tv("ECHO", 44f, "#F2F2F2", true))
            addView(tv("text only. no noise.", 14f, "#888888").apply { setPadding(0, 0, 0, dp(40)) })
            addView(msg)
            addView(input, LinearLayout.LayoutParams(-1, -2))
            addView(LinearLayout(context).apply { setPadding(0, dp(16), 0, 0); addView(paste); addView(go) }, LinearLayout.LayoutParams(-1, -2))
            addView(retry)
            addView(cancel)
        }
        setup = ScrollView(this).apply {
            isFillViewport = true; isClickable = true; setBackgroundColor(Color.parseColor("#0B0B0B"))
            addView(form, FrameLayout.LayoutParams(-1, -2))
        }
        status = tv("Connecting…", 14f, "#888888").apply { visibility = View.GONE }
        root.setBackgroundColor(Color.parseColor("#0B0B0B"))
        // Activity -> root FrameLayout -> WebView (match_parent). No scroll container, no touch interception: the WebView scrolls the site itself.
        root.addView(web)
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        root.addView(setup, FrameLayout.LayoutParams(-1, -1))
        homeBtn = EchoHomeButton(this, root) { goEchoHome() }   // below the download overlay, above the WebView
        dlOverlay = DownloadOverlay(this, root) { key -> cancelDownload(key) }; updater.overlay = dlOverlay   // added last: drawn above the WebView and the connect screen
        setContentView(root, ViewGroup.LayoutParams(-1, -1))

        val u = prefs.getString("url", null)
        if (u == null) showSetup(null)
        else {
            setup.visibility = View.GONE
            // restored state = no reload after the system recreated the Activity, but only if it still belongs to the configured site (never an obsolete URL)
            val list = if (s != null) web.restoreState(s) else null
            // Cold launch from a notification: the first load goes straight to its destination (same site only). A restored Activity never replays an old tap.
            val tapped = takeNotifRoute(intent); pendingRoute = if (s == null) tapped else null
            if (list == null || !sameSite(list.currentItem?.url)) { clearHistoryOnFinish = true; loadConfigured(pendingRoute?.let { r -> siteBase()?.let { NotifRoute.url(it, r) } } ?: u) }
        }
    }

    /** One place that builds the WebView, so it can also be rebuilt if its renderer process dies. */
    private fun newWeb(): BgWebView {
        val w = BgWebView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0B0B"))
            layoutParams = FrameLayout.LayoutParams(-1, -1)
        }
        w.settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true; setGeolocationEnabled(true); mediaPlaybackRequiresUserGesture = false
            textZoom = 100                       // the system font size must not scale the site's popups/layout
            setSupportZoom(false); builtInZoomControls = false; displayZoomControls = false   // no pinch/double-tap zoom: it shifts fixed-position popups
        }
        w.addJavascriptInterface(Bridge(), "EchoAndroid")
        w.setDownloadListener { url, ua, cd, mime, _ ->
            // A download is not a failed page load: the 30 s page watchdog (timeoutRun) must not stop the load / reload the page under it.
            main.post { main.removeCallbacks(timeoutRun); reloading = false; startDownload(url, ua, cd, mime) }
        }
        if (Build.VERSION.SDK_INT >= 26) w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)  // keep the page's process alive in background
        w.webViewClient = object : WebViewClient() {
            // External links (social apps, mailto:/tel:/sms:, t.me, other sites) are handed to Android; ECHO's own pages stay in the WebView. See handleNavigation.
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean =
                handleNavigation(r.url, r.isForMainFrame, r.isRedirect)
            // Legacy overload (API < 24 only; never called on minSdk 26+, kept so both paths share one rule set)
            @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
            override fun shouldOverrideUrlLoading(v: WebView, url: String): Boolean =
                handleNavigation(try { Uri.parse(url) } catch (e: Exception) { null }, true, false)
            override fun onPageStarted(v: WebView, url: String, f: android.graphics.Bitmap?) {
                loadFailed = false; main.removeCallbacks(timeoutRun)
                if (v === web) { pageReady = false; updateHomeBtn(url) }
                if (v === web && EchoService.radioActive) { EchoService.radioActive = false; EchoService.radioState = "paused"; EchoService.instance?.refresh() }   // new page = old player gone; the new page reports again
                if (sameSite(url)) main.postDelayed(timeoutRun, 30000)   // slow load: give up after 30s and go through the retry path
            }
            override fun doUpdateVisitedHistory(v: WebView, url: String, isReload: Boolean) { if (v === web) { updateHomeBtn(url); if (sameSite(url)) WidgetPrompt.onRoute(this@MainActivity, v) { !updatePopup.isBlocking } } }   // back/forward and in-page navigations
            override fun onPageCommitVisible(v: WebView, url: String) {   // a real navigation / reload replaced the page: blob transfers it was feeding can never finish
                if (v === web && ::dlOverlay.isInitialized) blobDl.abortAll("page reloaded")
            }
            override fun onPageFinished(v: WebView, url: String) {
                main.removeCallbacks(timeoutRun); reloading = false
                if (v === web) updateHomeBtn(url)
                if (loadFailed) return                      // this is only the error page of a failed load
                failCount = 0; recovering = false; v.visibility = View.VISIBLE; status.visibility = View.GONE
                if (clearHistoryOnFinish) { clearHistoryOnFinish = false; v.clearHistory() }
                if (v === web) { pageReady = sameSite(url); applyPendingRoute() }   // a queued notification destination opens now
                saveCookie(); v.evaluateJavascript(pullJs, null); if (sameSite(url)) v.evaluateJavascript(BlobDownload.HOOK_JS, null); if (EchoService.muted) applyMute(); if (sameSite(url)) v.evaluateJavascript(radioJs, null)
            }
            override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) {
                if (!r.isForMainFrame || v !== web) return
                if (e.description?.contains("ERR_ABORTED") == true) return   // our own cancel / superseded navigation: not a failure
                if (!sameSite(r.url.toString())) return                      // links to other sites are not "ECHO unreachable"
                loadFailed = true; onMainFrameFailed(r.url.toString())
            }
            override fun onReceivedHttpError(v: WebView, r: WebResourceRequest, e: WebResourceResponse) {
                val c = e.statusCode
                if (!r.isForMainFrame || v !== web || !(c == 502 || c == 503 || c == 504 || c >= 520)) return   // tunnel / gateway down, not an app-level 4xx/500
                if (!sameSite(r.url.toString())) return
                loadFailed = true; onMainFrameFailed(r.url.toString())
            }
            override fun onRenderProcessGone(v: WebView, d: RenderProcessGoneDetail): Boolean {
                if (v === web) rebuildWeb()      // returning true keeps the app alive; a dead renderer otherwise leaves a blank, touch-dead WebView
                return true
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            // WebRTC microphone: validated and answered by handleWebPermission (origin + resource check, runtime RECORD_AUDIO prompt, graceful denial)
            override fun onPermissionRequest(req: PermissionRequest) { main.post { handleWebPermission(req) } }
            override fun onPermissionRequestCanceled(req: PermissionRequest) { main.post { pendingWebPerms.remove(req) } }
            // Shadow Hunt: navigator.geolocation. Origin check + runtime location prompt + graceful denial in handleGeo.
            override fun onGeolocationPermissionsShowPrompt(origin: String, cb: GeolocationPermissions.Callback) { main.post { handleGeo(origin, cb) } }
            override fun onGeolocationPermissionsHidePrompt() { main.post { pendingGeo.clear() } }
            override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                pending?.onReceiveValue(null); pending = cb
                try { startActivityForResult(p.createIntent(), 1) }
                catch (e: Exception) { pending?.onReceiveValue(null); pending = null }   // no file picker available: cancel cleanly instead of crashing
                return true
            }
        }
        return w
    }

    // ================= External links (Facebook, Instagram, WhatsApp, Gmail, YouTube, any other site, custom schemes) =================
    // Schemes that always stay inside the WebView (page internals, blob/data downloads handled by BlobDownload).
    private val inWebViewSchemes = setOf("about", "javascript", "data", "blob", "file", "content", "filesystem", "view-source")
    private var lastExtUrl: String? = null
    private var lastExtAt = 0L

    private fun isEchoUrl(u: Uri): Boolean {
        val h = u.host ?: return false
        return h.equals(hostOf(prefs.getString("url", null)), ignoreCase = true) || AppConfig.IN_APP_HOSTS.any { it.equals(h, ignoreCase = true) }
    }

    /** true = the navigation was taken over (launched outside, or swallowed as a duplicate); false = let the WebView load it. */
    private fun handleNavigation(u: Uri?, mainFrame: Boolean, redirect: Boolean): Boolean {
        if (u == null) return false
        val sc = u.scheme?.lowercase() ?: return false
        if (isTelegramUrl(u)) { main.post { openExternal(u) }; return true }   // same as before: any frame
        if (sc in inWebViewSchemes) return false
        if (sc == "http" || sc == "https") {
            if (!mainFrame) return false            // iframes (YouTube radio player, widgets) always load in place
            if (isEchoUrl(u)) return false          // ECHO pages, login, internal navigation
        }
        // A redirect that left ECHO was cancelled after the page's load had started: clear the load watchdog so it does not reload the page under the user.
        if (redirect) main.post { main.removeCallbacks(timeoutRun); reloading = false }
        main.post { openExternal(u) }
        return true
    }

    private fun startSafe(i: Intent): Boolean =
        try { startActivity(i); true } catch (e: ActivityNotFoundException) { false } catch (e: Exception) { false }

    private fun openExternal(u: Uri) {
        if (isFinishing || isDestroyed) return
        val key = u.toString(); val now = android.os.SystemClock.elapsedRealtime()
        if (key == lastExtUrl && now - lastExtAt < 1500) return      // the same link delivered twice (double tap / redirect echo): one launch only
        lastExtUrl = key; lastExtAt = now
        if (isTelegramUrl(u)) { openTelegram(u); return }
        val ok = when (u.scheme?.lowercase()) {
            "http", "https" ->
                // Android 11+: only a real (verified) app, never a browser, so the native app opens when it can; otherwise fall through to the browser.
                (Build.VERSION.SDK_INT >= 30 && startSafe(viewIntent(u).addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER))) || startSafe(viewIntent(u))
            "intent" -> { openIntentUri(key); return }
            "mailto", "sms", "smsto", "mms", "mmsto" -> startSafe(Intent(Intent.ACTION_SENDTO, u)) || startSafe(viewIntent(u))
            "tel" -> startSafe(Intent(Intent.ACTION_DIAL, u)) || startSafe(viewIntent(u))
            else -> startSafe(viewIntent(u))
        }
        if (ok) return
        webFallback(u)?.let { if (startSafe(viewIntent(it))) return }
        toast("No app was found to open this link.")
    }

    /** intent:// links: sanitised (no explicit component / selector / URI grants), then the link's own browser_fallback_url or Play Store. */
    private fun openIntentUri(s: String) {
        val i = try { Intent.parseUri(s, Intent.URI_INTENT_SCHEME) } catch (e: Exception) { null }
        if (i == null) { toast("This link could not be opened."); return }
        i.addCategory(Intent.CATEGORY_BROWSABLE); i.component = null; i.selector = null
        i.removeFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        if (startSafe(i)) return
        val fb = try { i.getStringExtra("browser_fallback_url")?.let { Uri.parse(it) } } catch (e: Exception) { null }
        if (fb != null && (fb.scheme == "http" || fb.scheme == "https") && startSafe(viewIntent(fb))) return
        i.`package`?.let { pkg -> if (startSafe(viewIntent(Uri.parse("market://details?id=$pkg")))) return }
        toast("No app was found to open this link.")
    }

    /** Web equivalent of an app-only link, used only when no app can open the original. Query values are kept. */
    private fun webFallback(u: Uri): Uri? {
        val sc = u.scheme?.lowercase() ?: return null
        if (sc == "tg") return telegramWebUrl(u)
        try {
            if (sc == "vnd.youtube") {
                val id = u.schemeSpecificPart.trimStart('/').substringBefore('?').substringBefore('&')
                return if (id.isNotEmpty()) Uri.parse("https://www.youtube.com/watch?v=$id") else null
            }
            if (!u.isHierarchical) return null
            when (sc) {
                "whatsapp" -> {
                    val b = Uri.Builder().scheme("https")
                    val phone = u.getQueryParameter("phone")?.filter { it.isDigit() }
                    if (!phone.isNullOrEmpty()) b.authority("wa.me").appendPath(phone) else b.authority("api.whatsapp.com").appendPath("send")
                    u.getQueryParameter("text")?.let { b.appendQueryParameter("text", it) }
                    return b.build()
                }
                "instagram" -> {
                    val n = u.getQueryParameter("username")
                    return Uri.parse(if (u.host == "user" && !n.isNullOrEmpty()) "https://www.instagram.com/${Uri.encode(n)}/" else "https://www.instagram.com/")
                }
                "fb" -> {
                    val id = u.pathSegments.firstOrNull()
                    return when (u.host) {
                        "profile" -> if (id != null) Uri.parse("https://www.facebook.com/profile.php?id=${Uri.encode(id)}") else null
                        "page" -> if (id != null) Uri.parse("https://www.facebook.com/${Uri.encode(id)}") else null
                        "facewebmodal" -> u.getQueryParameter("href")?.let { Uri.parse(it) }?.takeIf { it.scheme == "https" || it.scheme == "http" }
                        else -> Uri.parse("https://www.facebook.com/")
                    }
                }
                "market" -> u.getQueryParameter("id")?.let { return Uri.parse("https://play.google.com/store/apps/details?id=${Uri.encode(it)}") }
            }
        } catch (e: Exception) {}
        return null
    }

    // ================= Telegram links (tg:// and https://t.me/) =================
    private val telegramPackages = arrayOf("org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram")

    private fun isTelegramUrl(u: Uri): Boolean {
        val sc = u.scheme?.lowercase()
        if (sc == "tg") return true
        val h = u.host?.lowercase()
        return (sc == "https" || sc == "http") && (h == "t.me" || h == "telegram.me")
    }

    /** tg://resolve?domain=bot&start=X -> https://t.me/bot?start=X (same bot / start parameter), used only when no app can open the tg:// link. */
    private fun telegramWebUrl(u: Uri): Uri? {
        if (u.scheme?.lowercase() != "tg" || !u.isHierarchical) return null
        val b = Uri.Builder().scheme("https").authority("t.me")
        when (u.host?.lowercase()) {
            "resolve" -> {
                val domain = u.getQueryParameter("domain")
                val phone = u.getQueryParameter("phone")
                if (!domain.isNullOrEmpty()) b.appendPath(domain) else if (!phone.isNullOrEmpty()) b.appendPath("+$phone") else return null
                for (n in u.queryParameterNames) if (n != "domain" && n != "phone") u.getQueryParameter(n)?.let { b.appendQueryParameter(n, it) }
            }
            "join" -> { val inv = u.getQueryParameter("invite") ?: return null; b.appendPath("+$inv") }
            else -> return null
        }
        return b.build()
    }

    private fun viewIntent(u: Uri) = Intent(Intent.ACTION_VIEW, u).addCategory(Intent.CATEGORY_BROWSABLE)

    /** Telegram app first; any other handler of the same link next; then the https t.me link in a browser; never throws. */
    private fun openTelegram(u: Uri) {
        if (isFinishing || isDestroyed) return
        try {
            for (p in telegramPackages) {
                try { startActivity(viewIntent(u).setPackage(p)); return } catch (e: ActivityNotFoundException) {}
            }
            try { startActivity(viewIntent(u)); return } catch (e: ActivityNotFoundException) {}
        } catch (e: Exception) {}
        try {
            telegramWebUrl(u)?.let { startActivity(viewIntent(it)); return }
        } catch (e: Exception) {}
        toast("Telegram could not be opened. Please install Telegram or open the link in a browser.")
    }

    private fun rebuildWeb() {
        val old = web
        val keep = old.keepAlive
        if (::dlOverlay.isInitialized) blobDl.abortAll("page restarted")
        root.removeView(old); old.destroy()
        web = newWeb(); web.keepAlive = keep; pageReady = false
        root.addView(web, 0)
        val u = prefs.getString("url", null)
        if (u != null && setup.visibility != View.VISIBLE) {
            loadConfigured(u)
        }
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); web.saveState(out) }

    private fun showSetup(err: String?, linkChanged: Boolean = false, offline: Boolean = false) {
        setupFailMode = linkChanged || offline; recovering = false
        main.removeCallbacks(retryRun); main.removeCallbacks(timeoutRun); status.visibility = View.GONE
        val has = prefs.getString("url", null) != null
        notice.visibility = if (linkChanged) View.VISIBLE else View.GONE
        form.gravity = if (linkChanged) Gravity.CENTER_HORIZONTAL else Gravity.CENTER   // LINK CHANGED text sits at the top
        retry.visibility = if ((linkChanged || offline) && has) View.VISIBLE else View.GONE
        msg.text = err ?: ""; msg.visibility = if (err == null) View.GONE else View.VISIBLE
        input.setText(clip() ?: prefs.getString("url", ""))
        cancel.visibility = if (!has || linkChanged || offline) View.GONE else View.VISIBLE
        setup.visibility = View.VISIBLE; setup.scrollTo(0, 0)
    }

    private fun connect() {
        var u = input.text.toString().trim(); if (u.isEmpty()) return
        if (!u.startsWith("http")) u = "https://$u"
        if (hostOf(u) == null) { msg.text = "Link thik na."; msg.visibility = View.VISIBLE; return }
        val old = prefs.getString("url", null)
        if (hostOf(old) != hostOf(u)) { migrateCookies(old, u); web.clearCache(true) }   // HTTP cache only: cookies / storage / prefs stay
        prefs.edit().putString("url", u).apply()
        failCount = 0; setupFailMode = false; recovering = true; clearHistoryOnFinish = true
        setup.visibility = View.GONE; status.visibility = View.VISIBLE; web.visibility = View.INVISIBLE
        loadConfigured(u)
    }

    private fun saveCookie() {
        val u = prefs.getString("url", null) ?: return
        val live = CookieManager.getInstance().getCookie(u)
        live?.let { prefs.edit().putString("cookie", it).apply() }
        CookieManager.getInstance().flush()
        PushSync.onCookieSaved(this, live)   // signed in -> register the FCM token (no-op when done); session gone -> unregister it
    }

    // The page in the WebView is the only Radio player; it keeps running while the app is off screen (no native player, no handoff).
    override fun onStart() {
        super.onStart(); EchoService.visible = true; web.onResume(); web.resumeTimers(); if (EchoService.muted) applyMute(); pushRadioState(); EchoService.instance?.refresh()
        updatePopup.onStart()
        BatteryGate.check(this)   // asks for Battery = Unrestricted (skippable)
        applyPendingRoute()   // a notification destination that had to wait (page was recovering) opens once ECHO is back on screen
        checkForEchoUpdate()   // every cold launch and every return from background
        val away = if (leftAt > 0) android.os.SystemClock.elapsedRealtime() - leftAt else 0L
        leftAt = 0
        if (away >= RECOVERY_MIN_AWAY_MS) smartRecover()   // health probe only: healthy page = nothing happens, no reload however long we were away
    }
    private fun checkForEchoUpdate() {
        UpdateCheck.run(this) { result -> updatePopup.onResult(result) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        takeNotifRoute(intent)?.let { pendingRoute = it; applyPendingRoute() }   // warm launch from a notification: navigate inside the running page (queued if it is still loading)
        checkForEchoUpdate()   // singleTask launcher/deep-link opens reuse this Activity
    }

    override fun onStop() {
        super.onStop(); updatePopup.onStop(); saveCookie(); EchoService.visible = false; backArmedAt = 0L
        if (leftAt == 0L) leftAt = android.os.SystemClock.elapsedRealtime()
        main.removeCallbacks(probeRetryRun); main.removeCallbacks(probeTimeoutRun); probeToken++   // a probe must not outlive the visit; the next return starts a fresh one
        web.keepAlive = true   // the page is the only Radio player: it must keep running (never paused) while ECHO is off screen
        EchoService.instance?.refresh()
    }
    override fun onDestroy() { if (instance === this) { instance = null; EchoService.muted = false; EchoService.radioActive = false; EchoService.radioState = "paused"; EchoService.radioTrack = null; EchoService.instance?.refresh() }; try { unregisterReceiver(dlDone) } catch (e: Exception) {}; main.removeCallbacks(dlPoll); if (::dlOverlay.isInitialized) blobDl.abortAll("app closed"); updatePopup.dismiss(); updater.unregister(); pendingWebPerms.forEach { try { it.deny() } catch (e: Exception) {} }; pendingWebPerms.clear(); pendingGeo.forEach { try { it.cb.invoke(it.origin, false, false) } catch (e: Exception) {} }; pendingGeo.clear(); main.removeCallbacks(resetBack); exitToast?.cancel(); root.removeView(web); web.destroy(); super.onDestroy() }

    override fun onActivityResult(r: Int, c: Int, d: Intent?) {
        if (r == ApkUpdater.REQ_UNKNOWN_SOURCES) { updater.onSettingsReturn(); return }
        if (r == 1) { pending?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(c, d)); pending = null }
    }

    // Back order: native connect screen (only when shown for a load failure) -> topmost web layer (popup / dialog / admin sidebar / blackout) -> page history -> press-again-to-exit.
    private val closeLayerJs = """(function(){try{
var q=function(){return document.querySelector('dialog[open],.lb-ov,.rad-ov,#blackout,#nav.open')};
var o=q(); if(!o) return false;
if(o.tagName==='DIALOG'){o.close();return true}
(document.activeElement||document.body).dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',bubbles:true,cancelable:true}));
return q()!==o}catch(e){return false}})()"""


    // Pull-to-refresh (page side). Passive listeners only, never preventDefault. touchmove/touchend are attached ONLY after a touchstart
    // that began at the very top of the main page, outside popups / inputs / scrollers; any violation cancels the gesture.
    private val pullJs = """(function(){try{
if(window.__echoPtr)return; window.__echoPtr=1;
var TH=100,MAX=150,st=null,ind=null,HT=null;
var LAYERS='dialog[open],.lb-ov,.rad-ov,#blackout,#nav.open,[role=dialog],[aria-modal=true]';
var NAMES=/(^|[-_\s])(rad|radio|queue|player|mic|micmo|slider|modal|popup|overlay)([-_\s]|$)/i;
function top(){var s=document.scrollingElement||document.documentElement;return (s.scrollTop||0)<=0&&(window.pageYOffset||0)<=0&&(document.body.scrollTop||0)<=0}
function typing(){var a=document.activeElement;return !!a&&(/^(INPUT|TEXTAREA|SELECT)$/.test(a.tagName)||a.isContentEditable)}
function selecting(){var g=window.getSelection&&window.getSelection();return !!g&&!g.isCollapsed}
function layerOpen(){return !!document.querySelector(LAYERS)}
function bad(t){
 if(layerOpen()||typing()||selecting())return true;
 for(var e=t;e&&e.nodeType===1&&e!==document.body&&e!==document.documentElement;e=e.parentElement){
  var tg=e.tagName; if(/^(INPUT|TEXTAREA|SELECT|VIDEO|AUDIO|IFRAME)$/.test(tg)||e.isContentEditable||e.getAttribute('role')==='slider')return true;
  if(NAMES.test((typeof e.className==='string'?e.className:'')+' '+(e.id||'')))return true;
  var c=getComputedStyle(e);
  if(c.position==='fixed')return true;
  if(/(auto|scroll)/.test(c.overflowY+c.overflowX)&&(e.scrollHeight>e.clientHeight+1||e.scrollWidth>e.clientWidth+1))return true;
 }return false}
function show(p){
 if(!ind){ind=document.createElement('div');ind.style.cssText='position:fixed;left:50%;top:0;width:28px;height:28px;margin-left:-14px;border-radius:50%;background:#1A1A1A;border:2px solid #888;border-top-color:#F2F2F2;box-sizing:border-box;pointer-events:none;z-index:2147483000;opacity:0';document.body.appendChild(ind)}
 var y=Math.min(p,MAX)*0.6-28;ind.style.transform='translateY('+y+'px) rotate('+(p*3)+'deg)';ind.style.opacity=String(Math.min(1,p/TH))}
function end(){if(HT){clearTimeout(HT);HT=null}document.removeEventListener('touchmove',mv,{passive:true});document.removeEventListener('touchend',up,{passive:true});document.removeEventListener('touchcancel',cx,{passive:true});
 if(ind){ind.remove();ind=null} st=null}
function cx(){end()}
function hold(){HT=null;if(st&&st.dy>=TH&&top()&&!layerOpen()&&!typing()&&!selecting()){end();if(window.EchoAndroid&&EchoAndroid.openIconSettings)EchoAndroid.openIconSettings()}}
function mv(e){
 if(!st)return;
 if(e.touches.length!==1||!top()||layerOpen()||typing()){end();return}
 var t=e.touches[0],dy=t.clientY-st.y,dx=t.clientX-st.x;
 if(dy<-8||Math.abs(dx)>Math.abs(dy)*0.6&&Math.abs(dx)>12){end();return}
 if(dy>12){st.dy=dy;show(dy)}
 if(dy>=TH){if(!HT)HT=setTimeout(hold,8000)}else if(HT){clearTimeout(HT);HT=null}}
function up(){
 var ok=st&&st.dy>=TH&&top()&&!layerOpen()&&!typing()&&!selecting();end();
 if(ok){if(window.EchoAndroid&&EchoAndroid.reload)EchoAndroid.reload();else location.reload()}}
document.addEventListener('touchstart',function(e){
 if(st||e.touches.length!==1||!top()||bad(e.target))return;
 st={y:e.touches[0].clientY,x:e.touches[0].clientX,dy:0};
 document.addEventListener('touchmove',mv,{passive:true});document.addEventListener('touchend',up,{passive:true});document.addEventListener('touchcancel',cx,{passive:true})
},{passive:true});
}catch(e){}})()"""

    // Back on the root screen never opens the connect screen (or anything else): first press shows a hint, a second press within 2 s exits.
    private var backArmedAt = 0L
    private var exitToast: Toast? = null
    private val resetBack = Runnable { backArmedAt = 0L }

    private fun backInPage() {
        if (web.canGoBack()) { backArmedAt = 0L; web.goBack(); return }   // other pages: normal page history
        val now = android.os.SystemClock.elapsedRealtime()
        if (backArmedAt != 0L && now - backArmedAt <= 2000L) {
            backArmedAt = 0L; main.removeCallbacks(resetBack); exitToast?.cancel(); finish(); return
        }
        backArmedAt = now
        main.removeCallbacks(resetBack); main.postDelayed(resetBack, 2000L)
        exitToast?.cancel(); exitToast = Toast.makeText(this, "Press back again to exit", Toast.LENGTH_SHORT).also { it.show() }
    }

    override fun onBackPressed() {
        if (updatePopup.isBlocking) return   // mandatory update gate: Back does nothing
        if (setup.visibility == View.VISIBLE) {
            if (!setupFailMode && prefs.getString("url", null) != null) setup.visibility = View.GONE else super.onBackPressed()
            return
        }
        var done = false
        val fallback = Runnable { if (!done) { done = true; backInPage() } }   // if the page does not answer, Back still works
        main.postDelayed(fallback, 400)
        web.evaluateJavascript(closeLayerJs) { r ->
            if (done) return@evaluateJavascript
            done = true; main.removeCallbacks(fallback)
            if (r != "true") backInPage()
        }
    }
}
