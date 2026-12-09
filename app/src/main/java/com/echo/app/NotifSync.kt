package com.echo.app

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * ONE place that turns the server's notification list into phone alerts. Called by EchoService.notifLoop (polling fallback) and by
 * EchoFirebaseMessagingService (FCM "sync" wake-up). @Synchronized + the per-account cursor mean the two callers can never show the
 * same notification twice (Notifier also derives the Android id from the server id).
 * It needs no Activity and no running service: the session cookie comes from SharedPreferences "echo".
 */
object NotifSync {
    const val POLL_FAST_MS = 15_000L        // no push registered for this account: the old 15 s poll
    const val POLL_SLOW_MS = 5 * 60_000L    // push registered: polling is only a fallback

    private fun isRead(o: JSONObject) = o.opt("read").let { it == true || (it is Number && it.toInt() != 0) }

    @Synchronized
    fun pollOnce(ctx: Context) {
        val app = ctx.applicationContext
        val prefs = app.getSharedPreferences("echo", Context.MODE_PRIVATE)
        var c: HttpURLConnection? = null
        try {
            val cookie = prefs.getString("cookie", null)
            val acct = NotifAccount.key(cookie) ?: return   // read BEFORE the request, so the answer and the cursor always belong to the same session; no session = nothing to ask
            val base = Uri.parse(AppConfig.SITE_URL).let { "${it.scheme}://${it.authority}" }
            c = (URL("$base/api/notifications").openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000; readTimeout = 10000   // short: an FCM wake-up only has a few seconds of guaranteed run time
                setRequestProperty("Cookie", cookie)
            }
            if (c.responseCode == 200) {   // 401 (signed out / expired), server errors and no network change nothing: the cursor stays where it was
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
                if (seen >= 0 && !EchoService.visible) fresh.take(5).reversed().forEach {
                    try { Notifier.show(app, NotificationFormatter.format(it), it.getLong("id")) } catch (e: Exception) {}   // one odd row must not block the others
                }
                if (max != seen || !prefs.contains(key)) prefs.edit().putLong(key, max).remove("nid").apply()   // an account's first poll only records its latest id: no flood
            }
        } catch (e: Exception) { /* offline / logged out: the next poll or push tries again */ }
        finally { try { c?.disconnect() } catch (e: Exception) {} }
    }

    /** How long the polling fallback waits: 5 minutes while this account's push token is registered, else the old 15 seconds. */
    fun interval(ctx: Context): Long = if (PushSync.registeredForCurrent(ctx)) POLL_SLOW_MS else POLL_FAST_MS
}
