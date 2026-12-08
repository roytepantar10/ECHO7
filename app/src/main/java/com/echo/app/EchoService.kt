package com.echo.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Keeps ECHO alive while the app is closed (foreground service) and turns new server notifications into phone alerts.
 * It does NOT play audio: the Radio is played only by the page inside the WebView.
 * The MediaSession below is only a REMOTE CONTROL for that page player: Play/Pause is forwarded to the page, and the state shown comes back FROM the page.
 */
class EchoService : Service() {
    companion object {
        @Volatile var visible = false   // true while the app screen is open
        @Volatile var instance: EchoService? = null
        const val ACTION_MUTE = "com.echo.app.TOGGLE_MUTE_RADIO"
        @Volatile var muted = false     // mirrors the page's Radio mute state (owned by MainActivity)
        const val ACTION_RADIO_PLAY = "com.echo.app.RADIO_PLAY"
        const val ACTION_RADIO_PAUSE = "com.echo.app.RADIO_PAUSE"
        // Radio state REPORTED BY THE PAGE (MainActivity.Bridge.radioState). Never set from a command: only the page's real player decides.
        @Volatile var radioState = "paused"   // "playing" | "buffering" | "paused"
        @Volatile var radioActive = false     // the page has a Radio that can play / is being listened to (false = no Play/Pause controls)
        @Volatile var radioTrack: String? = null
    }

    private val prefs by lazy { getSharedPreferences("echo", MODE_PRIVATE) }
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    @Volatile private var state: JSONObject? = null
    private var lock: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var shownText = ""
    private var session: MediaSession? = null   // remote control only: no audio, no AudioTrack, no focus handling

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i?.action == ACTION_MUTE) {   // notification Mute/Unmute: forwarded to the page's Radio player (volume only, playback keeps running)
            ui.post { MainActivity.instance?.toggleMuteFromNotification() }
            return START_STICKY
        }
        if (i?.action == ACTION_RADIO_PLAY || i?.action == ACTION_RADIO_PAUSE) {   // notification Play/Pause: forwarded to the page's Radio player; the real result comes back from the page
            val cmd = if (i.action == ACTION_RADIO_PLAY) "play" else "pause"
            ui.post { MainActivity.instance?.radioCommand(cmd) }
            return START_STICKY
        }
        try { showFg(true) } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }   // system refused a background foreground start: end cleanly instead of crashing
        if (!running) {
            running = true; instance = this
            lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "echo:live").apply { acquire() }
            @Suppress("DEPRECATION")
            wifi = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "echo:wifi").apply { acquire() }
            try { ensureSession() } catch (e: Exception) {}   // a MediaSession problem must never stop the service
            Thread { radioLoop() }.start(); Thread { notifLoop() }.start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false; instance = null
        try { session?.isActive = false; session?.release() } catch (e: Exception) {}; session = null
        lock?.release(); wifi?.release(); super.onDestroy()
    }

    fun refresh() { ui.post { try { showFg() } catch (e: Exception) {} } }

    // ---- MediaSession: lock screen + system media panel. It only forwards Play/Pause to the page player. ----
    private fun ensureSession(): MediaSession = session ?: MediaSession(this, "ECHO").apply {
        setCallback(object : MediaSession.Callback() {
            override fun onPlay() { ui.post { MainActivity.instance?.radioCommand("play") } }
            override fun onPause() { ui.post { MainActivity.instance?.radioCommand("pause") } }
            override fun onStop() { ui.post { MainActivity.instance?.radioCommand("pause") } }   // ECHO has no "stop": pause is the safe equivalent
        })
        session = this
    }

    /** Mirrors the page-reported state into the session. */
    private fun updateSession(track: String?) {
        val s = try { ensureSession() } catch (e: Exception) { return }
        val ps = when (radioState) { "playing" -> PlaybackState.STATE_PLAYING; "buffering" -> PlaybackState.STATE_BUFFERING; else -> PlaybackState.STATE_PAUSED }
        s.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)
            .setState(ps, PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (ps == PlaybackState.STATE_PLAYING) 1f else 0f).build())
        s.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, track ?: "ECHO Radio")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "ECHO").build())
        s.isActive = radioActive   // no playable Radio = no media controls on the lock screen / media panel
    }

    // ---- foreground notification (shows now playing) ----
    private fun showFg(force: Boolean = false) {
        val track = state?.optString("current_track")?.takeIf { it.isNotBlank() && it != "null" } ?: radioTrack?.takeIf { it.isNotBlank() }
        val active = radioActive; val rs = radioState
        val text = (track?.let { "♪ $it" } ?: "Live") + (if (active && rs == "paused") " · Paused" else "") + if (muted) " · Muted" else ""
        val key = "$text|$active|$rs|$muted"
        if (!force && key == shownText) return   // nothing new to show
        shownText = key
        try { updateSession(track) } catch (e: Exception) {}
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("live2", "ECHO live", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val mute = PendingIntent.getService(this, 1, Intent(this, EchoService::class.java).setAction(ACTION_MUTE), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val icon = if (muted) android.R.drawable.ic_lock_silent_mode else android.R.drawable.ic_lock_silent_mode_off
        @Suppress("DEPRECATION")
        val b = Notification.Builder(this, "live2").setContentTitle("ECHO — live")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_chat).setOngoing(true).setContentIntent(open)
        if (active) {   // Play/Pause first (icon + label follow the REAL state reported by the page), then the existing Mute/Unmute
            val playing = rs != "paused"
            val pp = PendingIntent.getService(this, if (playing) 3 else 2,
                Intent(this, EchoService::class.java).setAction(if (playing) ACTION_RADIO_PAUSE else ACTION_RADIO_PLAY), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this,
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play), if (playing) "Pause" else "Play", pp).build())
        }
        b.addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, icon), if (muted) "Unmute" else "Mute", mute).build())
        if (active) try {
            b.setStyle(Notification.MediaStyle().setMediaSession(ensureSession().sessionToken).setShowActionsInCompactView(0, 1))
        } catch (e: Exception) {}
        val n = b.build()
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, n)
    }

    // ---- radio state (SSE): only used to show the current track in the notification ----
    private fun base(): String = Uri.parse(AppConfig.SITE_URL).let { "${it.scheme}://${it.authority}" }

    private fun conn(path: String, timeout: Int) = (URL(base() + path).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15000; readTimeout = timeout
        prefs.getString("cookie", null)?.let { setRequestProperty("Cookie", it) }
    }

    private fun radioLoop() {
        var wait = 3000L
        while (running) {
            try {
                val c = conn("/api/radio/stream", 70000); c.setRequestProperty("Accept", "text/event-stream")
                c.inputStream.bufferedReader().use { r ->
                    wait = 3000
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.startsWith("data: ")) { state = JSONObject(line.substring(6)); refresh() }
                    }
                }
            } catch (e: Exception) { /* network drop: reconnect below */ }
            try { Thread.sleep(wait) } catch (e: Exception) {}
            wait = minOf(wait * 2, 30000)
        }
    }

    // ---- notifications: poll the server's own notification list ----
    private fun isRead(o: JSONObject) = o.opt("read").let { it == true || (it is Number && it.toInt() != 0) }

    private fun notifLoop() {
        while (running) {
            try {
                val acct = NotifAccount.key(prefs.getString("cookie", null))   // read BEFORE the request, so the answer and the cursor always belong to the same session
                val c = conn("/api/notifications", 20000)
                if (acct != null && c.responseCode == 200) {   // 401 (signed out / expired), server errors and no network change nothing: the cursor stays where it was
                    val arr = JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("notifications")
                    val key = "nid_$acct"
                    // Per-account cursor. Upgrade from the old single "nid": ids are global and only grow, so adopting it once can never hide a newer notification.
                    val seen = if (prefs.contains(key)) prefs.getLong(key, -1) else prefs.getLong("nid", -1); var max = seen
                    val fresh = ArrayList<JSONObject>()
                    for (k in 0 until arr.length()) {
                        val o = arr.getJSONObject(k); val id = o.getLong("id")
                        if (id > max) max = id
                        if (id > seen && !isRead(o)) fresh.add(o)
                    }
                    if (seen >= 0 && !visible) fresh.take(5).reversed().forEach {
                        try { Notifier.show(this, NotificationFormatter.format(it), it.getLong("id")) } catch (e: Exception) {}   // one odd row must not block the others
                    }
                    if (max != seen || !prefs.contains(key)) prefs.edit().putLong(key, max).remove("nid").apply()   // an account's first poll only records its latest id: no flood
                }
                c.disconnect()
            } catch (e: Exception) { /* offline / logged out: try again */ }
            try { Thread.sleep(15000) } catch (e: Exception) {}
        }
    }
}

object Notifier {
    /** Plain alert that just opens ECHO (used by the page bridge). */
    fun show(c: Context, title: String, body: String) = post(c, title, body, null, System.currentTimeMillis().toInt())

    /** Server notification: its tap carries the validated destination. The Android id comes from the server id, so the same notification can never appear twice. */
    fun show(c: Context, n: FormattedNotification, serverId: Long) =
        post(c, n.title, n.body, NotifRoute.safe(n.route), (0x40000000 or (serverId and 0x3FFFFFFFL).toInt()), serverId)

    private fun post(c: Context, title: String, body: String, route: String?, id: Int, serverId: Long = 0L) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("alerts", "ECHO alerts", NotificationManager.IMPORTANCE_HIGH))
        val pi = if (route == null) PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        else PendingIntent.getActivity(c, id, Intent(c, MainActivity::class.java).setAction(NotifRoute.ACTION_OPEN)
            .putExtra(NotifRoute.EXTRA_ROUTE, route).putExtra(NotifRoute.EXTRA_NID, serverId),   // own request code per notification: one alert never overwrites another's destination
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Notification.Builder(c, "alerts")
            .setContentTitle(title).setContentText(body).setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentIntent(pi).setAutoCancel(true)
        if (body.length > 40 || body.contains('\n')) b.setStyle(Notification.BigTextStyle().bigText(body))   // long broadcasts stay readable when expanded
        nm.notify(id, b.build())
    }
}
