package com.echo.app

import org.json.JSONObject

/** Where a notification tap should land inside ECHO. [NONE] = just open the app. */
enum class NotifDest { NONE, POST, STORY_LIKES, COMMENT, RADIO, PROFILE, MESSAGES, ANON_LETTER, ANON_LETTERS, SUPPORT, WALKIE, SONGS, GROCERY }

/** One phone alert: what it says, and where its tap goes ([dest] + [destId]; [route] is the same thing as a site-relative address, or null). */
class FormattedNotification(val title: String, val body: String, val dest: NotifDest, val destId: String?, val route: String?)

/**
 * The ONE place that turns a row of GET /api/notifications into alert text + a tap destination.
 * It mirrors the website's own notification list (static/app.js, notificationsView) and uses only fields the API really sends.
 * Internal markers (STORY:1, PHOTO:2, COMMENT:3, ECOIN:+5 ...) are read here and never shown.
 */
object NotificationFormatter {
    const val TITLE = "ECHO"

    private val RADIO = Regex("^RADIO(:\\d+)?$")
    private val COMMENT = Regex("^COMMENT:(\\d+)$")
    private val PHOTO = Regex("^PHOTO:(\\d+)$")
    private val STORY = Regex("^STORY:(\\d+)$")
    private val THROW = Regex("^THROW:([\\w-]+)$")
    private val WALKIE = Regex("^WALKIE_REQUEST:(\\d+)$")
    private val SONG = Regex("^SONG:\\d+:(\\w+)$")
    private val ECOIN_DAILY = Regex("^ECOIN_DAILY:(\\d{1,13})$")
    private val ECOIN = Regex("^ECOIN:([+-])(\\d{1,13})(?:\\n([\\s\\S]*))?$")
    /** Anything that looks like one of the server's internal body markers: never shown as text. */
    private val MARKER = Regex("^(STORY|PHOTO|COMMENT|RADIO|SONG|THROW|WALKIE_REQUEST|ANON_LETTER|ANON_PKG|ECOIN|ECOIN_DAILY|EVERYONE)(:[\\s\\S]*)?$")
    private val USERNAME = Regex("^[a-z0-9_]{3,20}$")
    private val THROW_ITEMS = mapOf(
        "rotten-egg" to "a ROTTEN EGG", "rotten-tomato" to "a ROTTEN TOMATO", "dinosaur-poop" to "DINOSAUR POOP",
        "jinner-hishu" to "a JINNER HISHU BUCKET", "cat-holy-water" to "CAT HOLY WATER")

    private fun str(o: JSONObject, k: String): String? =
        if (o.isNull(k)) null else o.optString(k).trim().takeIf { it.isNotEmpty() && it != "null" }
    private fun id(o: JSONObject, k: String): Long? = if (o.isNull(k)) null else o.optLong(k, 0L).takeIf { it > 0 }
    private fun flag(o: JSONObject, k: String): Boolean = o.opt(k).let { it == true || (it is Number && it.toInt() != 0) }
    private fun thousands(n: String): String = n.toLongOrNull()?.let { String.format(java.util.Locale.US, "%,d", it) } ?: n

    /** "@a" / "@a and @b" / "@a, @b and 5 others". Blocked users arrive as a "solus_void_…" alias with void=true: shown as "Solus void", never as a name. */
    private fun shown(u: String): String = if (u.startsWith("solus_void_")) "Solus void" else "@$u"
    private fun who(o: JSONObject): String? {
        val likers = o.optJSONArray("likers")
        val names = ArrayList<String>()
        if (likers != null) for (i in 0 until likers.length()) likers.optString(i).trim().takeIf { it.isNotEmpty() && it != "null" }?.let { names.add(shown(it)) }
        if (names.isEmpty()) str(o, "username")?.let { names.add(shown(it)) }
        if (names.isEmpty()) return null
        val others = if (likers != null) o.optInt("others", 0).coerceAtLeast(0) else 0
        return when {
            names.size == 1 && others == 0 -> names[0]
            names.size == 1 -> "${names[0]} and $others ${if (others == 1) "other" else "others"}"
            others == 0 -> "${names[0]} and ${names[1]}"
            else -> "${names[0]}, ${names[1]} and $others ${if (others == 1) "other" else "others"}"
        }
    }

    /** A real, linkable username (not blocked/veiled), or null. */
    private fun linkUser(o: JSONObject): String? = str(o, "username")?.takeIf { !flag(o, "void") && USERNAME.matches(it) }

    private fun out(body: String, dest: NotifDest = NotifDest.NONE, destId: String? = null, route: String? = null) =
        FormattedNotification(TITLE, body, if (route == null) NotifDest.NONE else dest, if (route == null) null else destId, route)

    private fun post(text: String, postId: Long?) = if (postId != null) out(text, NotifDest.POST, postId.toString(), "#/p/$postId") else out(text)
    private fun profile(text: String, o: JSONObject) = linkUser(o).let { if (it != null) out(text, NotifDest.PROFILE, it, "#/u/$it") else out(text) }

    fun format(o: JSONObject): FormattedNotification {
        val kind = str(o, "kind") ?: ""
        val body = str(o, "body")
        val postId = id(o, "post_id")
        val name = who(o)
        return when (kind) {
            "like" -> like(o, body, postId, name)
            "comment" -> post(if (name != null) "$name commented on your post." else "New comment on your post.", postId)
            "reply" -> post(if (name != null) "$name replied to your comment." else "New reply to your comment.", postId)
            "follow" -> profile(if (name != null) "$name started following you." else "You have a new follower.", o)
            "mention" -> mention(o, body, postId, name)
            "message" -> message(o, name)
            "broadcast" -> broadcast(o, body, name)
            "walkie_request" -> {
                val req = body?.let { WALKIE.find(it)?.groupValues?.get(1) }
                out(if (name != null) "$name sent you a Walkie-Talkie friend request." else "New Walkie-Talkie friend request.",
                    NotifDest.WALKIE, req, "/walkie_preview.html" + (if (req != null) "?walkie_request=$req" else ""))
            }
            "song_request" -> {
                val what = when (body?.let { SONG.find(it)?.groupValues?.get(1) }) {   // SONG:<id>:<song|playlist|list>
                    "song" -> "requested a song." to "New song request."
                    "playlist" -> "sent a YouTube playlist." to "New YouTube playlist request."
                    else -> "sent a song list." to "New song list request."
                }
                out(if (name != null) "$name ${what.first}" else what.second, NotifDest.SONGS, null, "#/requested-songs")
            }
            "throw" -> {
                val item = body?.let { THROW.find(it)?.groupValues?.get(1) }?.let { THROW_ITEMS[it] } ?: "something"
                out(if (name != null) "$name threw $item at you." else "You were hit with $item.",   // no sender in the API = none invented
                    NotifDest.GROCERY, null, "#/grocery-store")
            }
            else -> out(fallback(body))
        }
    }

    /** Unknown / uninterpretable: the server's own text when it is real text, never an internal marker. */
    private fun fallback(body: String?): String = body?.takeIf { !MARKER.matches(it) } ?: "New notification"

    private fun like(o: JSONObject, body: String?, postId: Long?, name: String?): FormattedNotification {
        fun text(target: String) = if (name != null) "$name liked your $target." else "Your $target got a new like."
        if (postId != null) return post(text("post"), postId)                                   // Post Like: the only like with a post_id
        val b = body ?: ""
        STORY.find(b)?.let { val sid = it.groupValues[1]; return out(text("story"), NotifDest.STORY_LIKES, sid, "#/story/$sid/likes") }
        COMMENT.find(b)?.let {                                                                   // the server adds cid + cpost (the comment's post)
            val cid = id(o, "cid") ?: it.groupValues[1].toLongOrNull(); val cpost = id(o, "cpost")
            return if (cid != null && cpost != null) out(text("comment"), NotifDest.COMMENT, "$cpost/$cid", "#/p/$cpost/c/$cid") else out(text("comment"))
        }
        if (RADIO.matches(b)) return out(text("Radio comment"), NotifDest.RADIO, null, "#/radio")
        if (PHOTO.matches(b)) return profile(text("profile picture"), o)                         // opens the liker's profile, as the website does
        return out(if (name != null) "$name sent you a like." else "You got a new like.")        // an unknown like target is never called a "post"
    }

    private fun mention(o: JSONObject, body: String?, postId: Long?, name: String?): FormattedNotification {
        val text = if (flag(o, "everyone") && body != null && !MARKER.matches(body))             // @everyone: the body IS the post text
            (if (name != null) "$name mentioned @everyone: " else "@everyone: ") + body
        else if (name != null) "$name mentioned you." else "You were mentioned."
        return if (postId != null) post(text, postId) else out(text, NotifDest.RADIO, null, "#/radio")
    }

    private fun message(o: JSONObject, name: String?): FormattedNotification {
        str(o, "anon_pkg")?.let { pk ->                                                          // admin notice about the user's own anonymous package
            val note = str(o, "note")?.let { " Admin's note: $it" } ?: ""
            return if (pk == "reactivated")
                out("Your anonymous package was reactivated. Your previous letters were cleared; buy a new package to use Anonymous again.$note", NotifDest.ANON_LETTERS, null, "#/anon-letters")
            else out("Your anonymous letter package was cancelled" + (str(o, "reason")?.let { " due to $it" } ?: "") + ".$note")
        }
        id(o, "anon_conv")?.let { conv ->                                                        // anonymous letter: the sender is never named (the API sends no username for it)
            val text = if (flag(o, "anonymous")) "Someone sent you an anonymous letter."
                       else if (name != null) "$name replied to your anonymous letter." else "You got a reply to your anonymous letter."
            return out(text, NotifDest.ANON_LETTER, conv.toString(), "#/anon-letter/$conv")
        }
        if (name == null) return out("ADMIN sent you a support message.", NotifDest.SUPPORT, null, "#/support")   // no actor = admin support
        val u = linkUser(o)
        return if (u != null) out("$name sent you a message.", NotifDest.MESSAGES, u, "#/messages/$u") else out("$name sent you a message.")
    }

    /** Broadcasts keep their own words. ECOINS notices are stored as markers and are spelled out here. No destination: the app just opens. */
    private fun broadcast(o: JSONObject, body: String?, name: String?): FormattedNotification {
        val b = body ?: return out("New broadcast")
        val anon = flag(o, "anonymous")
        if (!anon && name == null) {                                                             // admin / system
            ECOIN_DAILY.find(b)?.let { return out("+${thousands(it.groupValues[1])} ECOINS · Daily login reward") }
            ECOIN.find(b)?.let {
                val msg = it.groupValues[3].trim()
                return out("${it.groupValues[1]}${thousands(it.groupValues[2])} ECOINS" + if (msg.isNotEmpty()) " · $msg" else "")
            }
        }
        if (MARKER.matches(b)) return out("New notification")
        val from = if (anon) (str(o, "display_name") ?: "SOMEONE") else name                      // anonymous broadcast: only the alias the API provides
        return out(if (from != null) "$from: $b" else b)
    }
}

/** The only addresses a notification tap may open: the website's own notification destinations, as site-relative routes. Everything else is refused. */
object NotifRoute {
    const val ACTION_OPEN = "com.echo.app.OPEN_NOTIFICATION"
    const val EXTRA_ROUTE = "echo_route"
    const val EXTRA_NID = "echo_nid"
    private val ALLOWED = listOf(
        Regex("^#/p/\\d{1,18}$"), Regex("^#/p/\\d{1,18}/c/\\d{1,18}$"), Regex("^#/story/\\d{1,18}/likes$"), Regex("^#/radio$"),
        Regex("^#/u/[a-z0-9_]{3,20}$"), Regex("^#/messages/[a-z0-9_]{3,20}$"), Regex("^#/anon-letter/\\d{1,18}$"), Regex("^#/anon-letters$"),
        Regex("^#/support$"), Regex("^#/requested-songs$"), Regex("^#/grocery-store$"),
        Regex("^/walkie_preview\\.html(\\?walkie_request=\\d{1,18})?$"))

    /** The route if it is one of ECHO's known destinations, else null. No scheme, no host, no free text can pass. */
    fun safe(route: String?): String? = route?.takeIf { r -> r.length <= 80 && ALLOWED.any { it.matches(r) } }

    /** Full address on the configured ECHO site (never another host): hash routes sit on the site root, the Walkie page is its own path. */
    fun url(base: String, route: String): String = if (route.startsWith("#")) "$base/$route" else base + route
}

/**
 * Names the notification cursor of the account a saved session belongs to ("nid_<key>"), so one account's cursor is never used for another.
 * Flask's session cookie is signed, not encrypted: its first segment is the session data, which carries the account id ("uid").
 * Only that key is kept; nothing from the cookie is logged or stored. If the data cannot be read, a short hash of it stands in (still one cursor per login).
 * null = no session, or a session with no account in it (signed out).
 */
object NotifAccount {
    fun key(cookie: String?): String? {
        val v = cookie?.split(';')?.map { it.trim() }?.firstOrNull { it.startsWith("session=") }?.substring(8)?.takeIf { it.isNotEmpty() } ?: return null
        val zipped = v.startsWith(".")
        val payload = (if (zipped) v.substring(1) else v).substringBefore('.').takeIf { it.isNotEmpty() } ?: return null
        try {
            var raw = java.util.Base64.getUrlDecoder().decode(payload)
            if (zipped) {
                val inf = java.util.zip.Inflater(); inf.setInput(raw)
                val buf = ByteArray(8192); val bo = java.io.ByteArrayOutputStream()
                while (!inf.finished()) { val n = inf.inflate(buf); if (n <= 0) break; bo.write(buf, 0, n); if (bo.size() > 65536) break }
                inf.end(); raw = bo.toByteArray()
            }
            val uid = JSONObject(String(raw, Charsets.UTF_8)).optLong("uid", 0L)
            return if (uid > 0) "u$uid" else null
        } catch (e: Exception) {}
        return try {
            "h" + java.security.MessageDigest.getInstance("SHA-256").digest(payload.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
        } catch (e: Exception) { null }
    }
}
