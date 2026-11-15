package com.echo.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Keeps ECHO alive while the app is closed (foreground service) and turns new server notifications into phone alerts.
 * It does NOT play audio: the Radio is played only by the page inside the WebView.
 */
class EchoService : Service() {
    companion object {
        @Volatile var visible = false   // true while the app screen is open
        @Volatile var instance: EchoService? = null
        const val ACTION_MUTE = "com.echo.app.TOGGLE_MUTE_RADIO"
        @Volatile var muted = false     // mirrors the page's Radio mute state (owned by MainActivity)
    }

    private val prefs by lazy { getSharedPreferences("echo", MODE_PRIVATE) }
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    @Volatile private var state: JSONObject? = null
    private var lock: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var shownText = ""

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i?.action == ACTION_MUTE) {   // notification Mute/Unmute: forwarded to the page's Radio player (volume only, playback keeps running)
            ui.post { MainActivity.instance?.toggleMuteFromNotification() }
            return START_STICKY
        }
        try { showFg(true) } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }   // system refused a background foreground start: end cleanly instead of crashing
        if (!running) {
            running = true; instance = this
            lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "echo:live").apply { acquire() }
            @Suppress("DEPRECATION")
            wifi = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "echo:wifi").apply { acquire() }
            Thread { radioLoop() }.start(); Thread { notifLoop() }.start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false; instance = null
        lock?.release(); wifi?.release(); super.onDestroy()
    }

    fun refresh() { ui.post { try { showFg() } catch (e: Exception) {} } }

    // ---- foreground notification (shows now playing) ----
    private fun showFg(force: Boolean = false) {
        val track = state?.optString("current_track")?.takeIf { it.isNotBlank() && it != "null" }
        val text = (track?.let { "♪ $it" } ?: "Live") + if (muted) " · Muted" else ""
        if (!force && text == shownText) return   // nothing new to show
        shownText = text
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("live2", "ECHO live", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val mute = PendingIntent.getService(this, 1, Intent(this, EchoService::class.java).setAction(ACTION_MUTE), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val icon = if (muted) android.R.drawable.ic_lock_silent_mode else android.R.drawable.ic_lock_silent_mode_off
        @Suppress("DEPRECATION")
        val n = Notification.Builder(this, "live2").setContentTitle("ECHO — live")
            .setContentText(text)
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, icon), if (muted) "Unmute" else "Mute", mute).build())
            .setSmallIcon(android.R.drawable.stat_notify_chat).setOngoing(true).setContentIntent(open).build()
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

    private fun text(o: JSONObject): String {
        val u = o.optString("username").takeIf { it.isNotBlank() && it != "null" }
        val verb = when (o.optString("kind")) {
            "like" -> "liked your post"; "comment" -> "commented on your post"; "reply" -> "replied to you"
            "follow" -> "followed you"; "mention" -> "mentioned you"; "message" -> "sent you a message"; else -> "sent you an alert"
        }
        return if (u != null) "@$u $verb" else o.optString("body").takeIf { it.isNotBlank() && it != "null" } ?: "New notification"
    }

    private fun notifLoop() {
        while (running) {
            try {
                val c = conn("/api/notifications", 20000)
                if (c.responseCode == 200) {
                    val arr = JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("notifications")
                    val seen = prefs.getLong("nid", -1); var max = seen
                    val fresh = ArrayList<JSONObject>()
                    for (k in 0 until arr.length()) {
                        val o = arr.getJSONObject(k); val id = o.getLong("id")
                        if (id > max) max = id
                        if (id > seen && !isRead(o)) fresh.add(o)
                    }
                    if (seen >= 0 && !visible) fresh.take(5).reversed().forEach { Notifier.show(this, "ECHO", text(it)) }
                    if (max != seen) prefs.edit().putLong("nid", max).apply()   // first run only records the latest id: no flood
                }
                c.disconnect()
            } catch (e: Exception) { /* offline / logged out: try again */ }
            try { Thread.sleep(15000) } catch (e: Exception) {}
        }
    }
}

object Notifier {
    fun show(c: Context, title: String, body: String) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("alerts", "ECHO alerts", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        nm.notify(System.currentTimeMillis().toInt(), Notification.Builder(c, "alerts")
            .setContentTitle(title).setContentText(body).setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentIntent(pi).setAutoCancel(true).build())
    }
}
