package com.echo.app

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * FCM foundation (Phase 2). It only RECEIVES: it keeps the latest registration token for a later, authenticated sync and
 * inspects incoming messages structurally. It deliberately shows NOTHING and contacts NO server yet: an arbitrary push payload
 * is untrusted, and the real ECHO alert text/destination will come from the server's own notification list (NotificationFormatter).
 */
class EchoFirebaseMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        try {
            // Saved even when nobody is logged in: the token must survive until a later phase can register it with an ECHO session.
            EchoPushToken.save(applicationContext, token)
            debug("new FCM token stored (length=${token.length}); server sync pending")
        } catch (e: Exception) { warn("could not store FCM token", e) }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        try {
            val keys = message.data.size
            val hasNotificationPart = message.notification != null
            // Only counts are logged: never payload values (they may carry private message text), never the sender id or token.
            debug("FCM message received (dataKeys=$keys, notificationPart=$hasNotificationPart)")
            if (keys == 0) return   // empty / notification-only: nothing for ECHO to act on
            // Phase 3+ will decide what a valid ECHO push means. Until then nothing from the payload is displayed or trusted.
        } catch (e: Exception) { warn("ignored a malformed FCM message", e) }
    }

    override fun onDeletedMessages() {
        // FCM dropped queued messages (too many / too old). Later phases will catch up from the server's notification list.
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

    /** True while the current token has not yet been registered with the ECHO server (nothing registers it in Phase 2). */
    fun syncNeeded(c: Context): Boolean = prefs(c).getBoolean(KEY_SYNC, false)

    fun markSynced(c: Context) { prefs(c).edit().putBoolean(KEY_SYNC, false).apply() }
}
