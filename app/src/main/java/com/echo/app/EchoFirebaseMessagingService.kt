package com.echo.app

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * FCM wake-up. The server sends ONLY a data-only signal {"type":"sync"}: it carries no text. On that signal the app fetches the
 * server's own notification list (NotifSync.pollOnce) and shows the alerts with the usual NotificationFormatter + Notifier.
 * Nothing from a push payload is ever displayed, trusted or logged; any other payload is ignored.
 * A new registration token is stored and sent to the ECHO server by PushSync (authenticated by the session cookie).
 */
class EchoFirebaseMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        try {
            // Saved even when nobody is logged in: it is registered as soon as an ECHO session exists (PushSync retries on every launch / page load).
            EchoPushToken.save(applicationContext, token)
            debug("new FCM token stored (length=${token.length}); server sync pending")
            PushSync.register(applicationContext)
        } catch (e: Exception) { warn("could not store FCM token", e) }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        try {
            val keys = message.data.size
            val hasNotificationPart = message.notification != null
            // Only counts are logged: never payload values (they may carry private message text), never the sender id or token.
            debug("FCM message received (dataKeys=$keys, notificationPart=$hasNotificationPart)")
            if (message.data["type"] != "sync") return   // only the server's wake-up signal is acted on; everything else is ignored
            NotifSync.pollOnce(applicationContext)        // synchronous: this already runs on FCM's worker thread; short network timeouts inside
        } catch (e: Exception) { warn("ignored a malformed FCM message", e) }
    }

    override fun onDeletedMessages() {
        // FCM dropped queued messages (too many / too old). Nothing is lost: the next "sync" signal or the polling fallback reads the server's notification list.
        debug("FCM reported deleted messages")
    }

    private fun debuggable(): Boolean = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    private fun debug(msg: String) { if (debuggable()) Log.d(TAG, msg) }
    private fun warn(msg: String, e: Exception) { Log.w(TAG, "$msg (${e.javaClass.simpleName})") }   // class name only: no message text that could echo a token/payload

    companion object { private const val TAG = "EchoFCM" }
}

/** Latest FCM registration token, in app-private storage SEPARATE from the "echo" prefs that hold the session cookie. */
object EchoPushToken {
    private const val FILE = "echo_push"
    private const val KEY_TOKEN = "fcm_token"
    private const val KEY_SYNC = "fcm_sync_needed"
    private const val KEY_AT = "fcm_token_at"

    private fun prefs(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun save(c: Context, token: String) {
        if (token.isBlank()) return
        prefs(c).edit().putString(KEY_TOKEN, token).putBoolean(KEY_SYNC, true).putLong(KEY_AT, System.currentTimeMillis()).apply()
    }

    /** The newest token, or null if Firebase has not issued one yet. Never log the returned value. */
    fun latest(c: Context): String? = prefs(c).getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }

    /** True while the current token has not yet been registered with the ECHO server (PushSync clears it after an HTTP 200). */
    fun syncNeeded(c: Context): Boolean = prefs(c).getBoolean(KEY_SYNC, false)

    fun markSynced(c: Context) { prefs(c).edit().putBoolean(KEY_SYNC, false).apply() }
}
