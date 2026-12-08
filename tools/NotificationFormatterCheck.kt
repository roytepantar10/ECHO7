// Standalone check of NotificationFormatter + NotifRoute (not part of the app build: no source set includes tools/).
// Run on a PC with kotlinc and an org.json jar:
//   kotlinc app/src/main/java/com/echo/app/NotificationFormatter.kt tools/NotificationFormatterCheck.kt -cp json.jar -d check.jar
//   java -cp check.jar:json.jar:kotlin-stdlib.jar NotificationFormatterCheckKt
import com.echo.app.NotifAccount
import com.echo.app.NotifRoute
import com.echo.app.NotificationFormatter
import org.json.JSONObject

var failed = 0; var ran = 0
fun check(name: String, json: String, body: String, route: String?) {
    val f = NotificationFormatter.format(JSONObject(json)); ran++
    val ok = f.title == "ECHO" && f.body == body && f.route == route && NotifRoute.safe(f.route) == route
    if (!ok) { failed++; println("FAIL $name\n  body : ${f.body}\n  route: ${f.route}") }
    if (Regex("(STORY|PHOTO|COMMENT|SONG|THROW|WALKIE_REQUEST|ANON_LETTER|ANON_PKG|ECOIN|ECOIN_DAILY):").containsMatchIn(f.body)) { failed++; println("FAIL $name: marker shown: ${f.body}") }
}
fun safe(name: String, route: String?, want: Boolean) { ran++; if ((NotifRoute.safe(route) != null) != want) { failed++; println("FAIL route $name: $route") } }

var ARGS = arrayOf<String>()
fun main(args: Array<String>) {
    ARGS = args
    // --- likes: one kind, five targets ---
    check("post like", """{"id":9,"kind":"like","post_id":41,"body":null,"username":"alice","likers":["alice"],"others":0}""", "@alice liked your post.", "#/p/41")
    check("post like x2", """{"id":9,"kind":"like","post_id":41,"body":null,"username":"alice","likers":["alice","bob"],"others":0}""", "@alice and @bob liked your post.", "#/p/41")
    check("post like x7", """{"id":9,"kind":"like","post_id":41,"body":null,"username":"alice","likers":["alice","bob"],"others":5}""", "@alice, @bob and 5 others liked your post.", "#/p/41")
    check("post like x3", """{"id":9,"kind":"like","post_id":41,"body":null,"username":"alice","likers":["alice","bob"],"others":1}""", "@alice, @bob and 1 other liked your post.", "#/p/41")
    check("story like", """{"id":9,"kind":"like","post_id":null,"body":"STORY:77","username":"alice"}""", "@alice liked your story.", "#/story/77/likes")
    check("comment like", """{"id":9,"kind":"like","post_id":null,"body":"COMMENT:77","cid":77,"cpost":12,"username":"alice","likers":["alice","bob"],"others":0}""", "@alice and @bob liked your comment.", "#/p/12/c/77")
    check("comment like, same number as a story", """{"id":9,"kind":"like","post_id":null,"body":"COMMENT:77","cid":77,"cpost":12,"username":"alice","likers":["alice"],"others":0}""", "@alice liked your comment.", "#/p/12/c/77")
    check("comment like, no post known", """{"id":9,"kind":"like","post_id":null,"body":"COMMENT:77","username":"alice"}""", "@alice liked your comment.", null)
    check("radio like", """{"id":9,"kind":"like","post_id":null,"body":"RADIO","username":"alice","likers":["alice"],"others":0}""", "@alice liked your Radio comment.", "#/radio")
    check("radio like id", """{"id":9,"kind":"like","post_id":null,"body":"RADIO:5","username":"alice","likers":["alice","bob"],"others":2}""", "@alice, @bob and 2 others liked your Radio comment.", "#/radio")
    check("photo like", """{"id":9,"kind":"like","post_id":null,"body":"PHOTO:3","username":"alice"}""", "@alice liked your profile picture.", "#/u/alice")
    check("unknown like", """{"id":9,"kind":"like","post_id":null,"body":"SOMETHING:3","username":"alice"}""", "@alice sent you a like.", null)
    check("blocked liker", """{"id":9,"kind":"like","post_id":null,"body":"PHOTO:3","username":"solus_void_ab12cd34ef","void":true}""", "Solus void liked your profile picture.", null)
    // --- other kinds ---
    check("comment", """{"id":9,"kind":"comment","post_id":5,"body":null,"username":"bob"}""", "@bob commented on your post.", "#/p/5")
    check("reply", """{"id":9,"kind":"reply","post_id":5,"body":null,"username":"bob"}""", "@bob replied to your comment.", "#/p/5")
    check("follow", """{"id":9,"kind":"follow","post_id":null,"body":null,"username":"bob"}""", "@bob started following you.", "#/u/bob")
    check("mention post", """{"id":9,"kind":"mention","post_id":8,"body":null,"username":"bob","everyone":false}""", "@bob mentioned you.", "#/p/8")
    check("mention radio", """{"id":9,"kind":"mention","post_id":null,"body":null,"username":"bob","everyone":false}""", "@bob mentioned you.", "#/radio")
    check("mention everyone", """{"id":9,"kind":"mention","post_id":8,"body":"Party tonight","username":"bob","everyone":true}""", "@bob mentioned @everyone: Party tonight", "#/p/8")
    check("message", """{"id":9,"kind":"message","post_id":null,"body":null,"username":"bob"}""", "@bob sent you a message.", "#/messages/bob")
    check("walkie", """{"id":9,"kind":"walkie_request","post_id":null,"body":"WALKIE_REQUEST:14","username":"bob","display_name":"Bob"}""", "@bob sent you a Walkie-Talkie friend request.", "/walkie_preview.html?walkie_request=14")
    check("walkie no id", """{"id":9,"kind":"walkie_request","post_id":null,"body":null,"username":"bob"}""", "@bob sent you a Walkie-Talkie friend request.", "/walkie_preview.html")
    check("song", """{"id":9,"kind":"song_request","post_id":null,"body":"SONG:3:song","username":"bob"}""", "@bob requested a song.", "#/requested-songs")
    check("playlist", """{"id":9,"kind":"song_request","post_id":null,"body":"SONG:3:playlist","username":"bob"}""", "@bob sent a YouTube playlist.", "#/requested-songs")
    check("song list", """{"id":9,"kind":"song_request","post_id":null,"body":"SONG:3:list","username":"bob"}""", "@bob sent a song list.", "#/requested-songs")
    check("throw", """{"id":9,"kind":"throw","post_id":null,"body":"THROW:rotten-tomato","username":"logan"}""", "@logan threw a ROTTEN TOMATO at you.", "#/grocery-store")
    check("throw unknown item", """{"id":9,"kind":"throw","post_id":null,"body":"THROW:new-thing","username":"logan"}""", "@logan threw something at you.", "#/grocery-store")
    check("throw no sender", """{"id":9,"kind":"throw","post_id":null,"body":"THROW:rotten-egg"}""", "You were hit with a ROTTEN EGG.", "#/grocery-store")
    // --- anonymous letters: the real sender is never in the row and never shown ---
    check("anon letter", """{"id":9,"kind":"message","post_id":null,"body":null,"anon_conv":31,"anonymous":true,"display_name":"SHADOW FOX","avatar":"/static/someone.png"}""", "Someone sent you an anonymous letter.", "#/anon-letter/31")
    check("anon reply", """{"id":9,"kind":"message","post_id":null,"body":null,"anon_conv":31,"username":"bob"}""", "@bob replied to your anonymous letter.", "#/anon-letter/31")
    // --- admin / system ---
    check("support", """{"id":9,"kind":"message","post_id":null,"body":null,"username":null}""", "ADMIN sent you a support message.", "#/support")
    check("pkg cancelled", """{"id":9,"kind":"message","post_id":null,"body":null,"anon_pkg":"cancelled","reason":"abuse","note":""}""", "Your anonymous letter package was cancelled due to abuse.", null)
    check("pkg cancelled note", """{"id":9,"kind":"message","post_id":null,"body":null,"anon_pkg":"cancelled","reason":"","note":"Be kind"}""", "Your anonymous letter package was cancelled. Admin's note: Be kind", null)
    check("pkg reactivated", """{"id":9,"kind":"message","post_id":null,"body":null,"anon_pkg":"reactivated","reason":"","note":""}""", "Your anonymous package was reactivated. Your previous letters were cleared; buy a new package to use Anonymous again.", "#/anon-letters")
    check("admin broadcast", """{"id":9,"kind":"broadcast","post_id":null,"body":"Server maintenance at 10 PM.\nSee you after!","username":null,"everyone":false}""", "Server maintenance at 10 PM.\nSee you after!", null)
    check("vip broadcast", """{"id":9,"kind":"broadcast","post_id":null,"body":"Hello all","username":"bob","everyone":false}""", "@bob: Hello all", null)
    check("anon broadcast", """{"id":9,"kind":"broadcast","post_id":null,"body":"Guess who","anonymous":true,"display_name":"SHADOW FOX","everyone":false}""", "SHADOW FOX: Guess who", null)
    check("daily", """{"id":9,"kind":"broadcast","post_id":null,"body":"ECOIN_DAILY:5","username":null}""", "+5 ECOINS · Daily login reward", null)
    check("ecoin gift", """{"id":9,"kind":"broadcast","post_id":null,"body":"ECOIN:+1500\nThanks for the help","username":null}""", "+1,500 ECOINS · Thanks for the help", null)
    check("ecoin take", """{"id":9,"kind":"broadcast","post_id":null,"body":"ECOIN:-30","username":null}""", "-30 ECOINS", null)
    check("old ecoin wording", """{"id":9,"kind":"broadcast","post_id":null,"body":"You received 1,000 ECOINS. Message: gg","username":null}""", "You received 1,000 ECOINS. Message: gg", null)
    check("caster notice", """{"id":9,"kind":"broadcast","post_id":null,"body":"You are a CASTER now!","username":null}""", "You are a CASTER now!", null)
    // --- unknown kinds: original body, never a marker, never "sent you an alert" ---
    check("unknown with text", """{"id":9,"kind":"future_kind","post_id":null,"body":"Something new happened","username":"bob"}""", "Something new happened", null)
    check("unknown with marker", """{"id":9,"kind":"future_kind","post_id":null,"body":"STORY:123","username":null}""", "New notification", null)
    check("empty", """{"id":9}""", "New notification", null)
    // --- destination validation ---
    safe("post", "#/p/12", true); safe("walkie", "/walkie_preview.html?walkie_request=4", true); safe("null", null, false)
    safe("external", "https://evil.example/#/p/1", false); safe("scheme-relative", "//evil.example/", false); safe("js", "javascript:alert(1)", false)
    safe("other page", "/admin", false); safe("hash junk", "#/p/1');alert(1)//", false); safe("bad user", "#/u/Alice/../x", false); safe("extra query", "/walkie_preview.html?walkie_request=4&x=http://e", false)
    // --- account key: cookies passed as arguments (pairs of <cookie> <expected key or "null">), e.g. real Flask session cookies ---
    val a = ARGS
    for (i in 0 until a.size / 2) { ran++; val k = NotifAccount.key(a[2 * i]); if ((k ?: "null") != a[2 * i + 1]) { failed++; println("FAIL account key $i: got $k, want ${a[2 * i + 1]}") } }
    ran++; if (NotifAccount.key(null) != null || NotifAccount.key("theme=og") != null) { failed++; println("FAIL account key: no session") }
    ran++; if (NotifAccount.key("session=%%%.x.y")?.startsWith("h") != true) { failed++; println("FAIL account key: unreadable session should fall back to a hash") }
    println(if (failed == 0) "OK $ran checks" else "FAILED $failed of $ran")
    if (failed != 0) System.exit(1)
}
