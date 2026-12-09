package com.echo.app

import android.content.Context
import android.net.Uri
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Registers this phone's FCM token with the ECHO server (POST /api/push/register, authenticated by the session cookie) and removes it
 * on sign-out (POST /api/push/unregister). Everything runs on a background thread and fails quietly: offline / 401 / any error just
 * leaves the token "sync needed" and the next trigger tries again. The token and the cookie are never logged.
 */
object PushSync {
    private const val TAG = "EchoPush"
    private const val FILE = "echo_push"           // same private file as EchoPushToken
    private const val KEY_ACCT = "fcm_registered_acct"   // NotifAccount.key() the token is registered for on the server
    private const val RETRY_MS = 30_000L           // after a failed attempt, triggers inside this window are ignored (keeps well under the server's rate limit)

    @Volatile private var busy = false
    @Volatile private var lastFail = 0L

    private fun push(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private fun cookie(c: Context): String? = c.getSharedPreferences("echo", Context.MODE_PRIVATE).getString("cookie", null)
    private fun registeredAcct(c: Context): String? = push(c).getString(KEY_ACCT, null)

    /** True while the token is registered on the server for the account that is signed in now. */
    fun registeredForCurrent(ctx: Context): Boolean {
        val c = ctx.applicationContext
        val acct = NotifAccount.key(cookie(c)) ?: return false
        return acct == registeredAcct(c) && !EchoPushToken.syncNeeded(c)
    }

    /** Safe to call from any thread, any number of times: a cheap no-op when already registered for this account. */
    fun register(ctx: Context) {
        val c = ctx.applicationContext
        try {
            if (NotifAccount.key(cookie(c)) == null) return        // nobody signed in: nothing to register yet
            if (registeredForCurrent(c)) return
            if (EchoPushToken.latest(c) != null) { start(c); return }
            // No token stored yet (first launch): ask Firebase for the current one, keep it, then register it.
            FirebaseMessaging.getInstance().token.addOnCompleteListener { t ->
                try {
                    val tok = if (t.isSuccessful) t.result else null
                    if (!tok.isNullOrBlank()) { EchoPushToken.save(c, tok); start(c) }
                } catch (e: Exception) { warn("token fetch failed", e) }
            }
        } catch (e: Exception) { warn("register not started", e) }
    }

    private fun start(c: Context) {
        if (busy || System.currentTimeMillis() - lastFail < RETRY_MS) return
        busy = true
        Thread {
            try {
                val cookie = cookie(c); val acct = NotifAccount.key(cookie); val token = EchoPushToken.latest(c)
                if (cookie != null && acct != null && token != null && !(acct == registeredAcct(c) && !EchoPushToken.syncNeeded(c))) {
                    if (post("/api/push/register", token, cookie) == 200) {
                        if (EchoPushToken.latest(c) == token) EchoPushToken.markSynced(c)   // a newer token that arrived meanwhile stays "sync needed"
                        push(c).edit().putString(KEY_ACCT, acct).apply()
                    } else lastFail = System.currentTimeMillis()
                }
            } catch (e: Exception) { lastFail = System.currentTimeMillis(); warn("register failed", e) }
            finally { busy = false }
        }.start()
    }

    /** Sign-out: tell the server to forget this phone's token. The stored account key is cleared only after the server answered 200, so a failed attempt is retried by the next trigger. */
    fun unregister(ctx: Context) {
        val c = ctx.applicationContext
        try {
            if (registeredAcct(c) == null) return
            val token = EchoPushToken.latest(c) ?: run { push(c).edit().remove(KEY_ACCT).apply(); return }
            if (busy || System.currentTimeMillis() - lastFail < RETRY_MS) return
            busy = true
            Thread {
                try {
                    if (post("/api/push/unregister", token, null) == 200) push(c).edit().remove(KEY_ACCT).apply()
                    else lastFail = System.currentTimeMillis()
                } catch (e: Exception) { lastFail = System.currentTimeMillis(); warn("unregister failed", e) }
                finally { busy = false }
            }.start()
        } catch (e: Exception) { warn("unregister not started", e) }
    }

    /**
     * Called by MainActivity right after it saved the WebView cookie (page finished / app left the screen), with the cookie the WebView
     * holds NOW. A valid session -> register (no-op when already done). No session any more but a registration stored -> sign-out -> unregister.
     */
    fun onCookieSaved(ctx: Context, liveCookie: String?) {
        if (NotifAccount.key(liveCookie) != null) register(ctx)
        else if (registeredAcct(ctx.applicationContext) != null) unregister(ctx)
    }

    private fun post(path: String, token: String, cookie: String?): Int {
        val base = Uri.parse(AppConfig.SITE_URL).let { "${it.scheme}://${it.authority}" }
        val c = URL(base + path).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 10000; c.readTimeout = 10000
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("X-Requested-With", "fetch")   // the server refuses every API write without this header
            if (cookie != null) c.setRequestProperty("Cookie", cookie)
            c.outputStream.use { it.write(JSONObject().put("token", token).toString().toByteArray(Charsets.UTF_8)) }
            return c.responseCode
        } finally { try { c.disconnect() } catch (e: Exception) {} }
    }

    private fun warn(msg: String, e: Exception) { Log.w(TAG, "$msg (${e.javaClass.simpleName})") }   // class name only: never a token, cookie or server text
}
