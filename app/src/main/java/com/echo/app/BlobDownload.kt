package com.echo.app

import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.util.Base64
import android.webkit.MimeTypeMap
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Saves downloads that DownloadManager cannot fetch (blob: and data: URLs, e.g. the ECHO backup ZIP built in the page).
 * The page itself hands the bytes over in chunks (a blob exists only inside the page), they are streamed into the public
 * Downloads folder and the result is verified (byte count, ZIP signature). Progress and result are shown as a notification + toast.
 * An APK (by file name or MIME type) is NOT saved to Downloads: its bytes go into a private temp file (<name>.apk.part), which is renamed and handed to
 * [onApk] only when every byte has arrived and the signature check passed; ApkUpdater then runs its normal APK check and package routing.
 * Chunk calls arrive on the WebView's JavaBridge thread, never the UI thread; each download is guarded by a one-time token.
 */
class BlobDownload(
    private val ctx: Context,
    private val say: (String) -> Unit,
    private val apkTarget: ((name: String, size: Long) -> File)? = null,   // reserves the final private file for an APK (throws ApkUpdater.ApkRefused with a user-facing message)
    private val onApk: ((File) -> Unit)? = null,                           // a complete APK file is ready
    private val ui: DownloadOverlay? = null                                 // in-app progress cards (null = toasts only)
) {
    private class Pending(val name: String, val mime: String?)
    private class Sess(val id: Int, val name: String, val total: Long, val out: OutputStream, val uri: Uri?, val file: File?, val apkFinal: File? = null) {
        var written = 0L; var lastPct = -1; var checked = false
        @Volatile var touched = System.currentTimeMillis()
        @Volatile var cancelled = false   // set by the user's Cancel: the page's next chunk call is refused, so the page stops sending
    }
    private val pending = ConcurrentHashMap<String, Pending>()
    private val sessions = ConcurrentHashMap<String, Sess>()
    private val ids = AtomicInteger(9000)
    private val nm: NotificationManager get() = ctx.getSystemService(NotificationManager::class.java)
    private fun key(s: Sess) = "b${s.id}"

    companion object {
        private const val CHANNEL = "downloads"
        private const val TAG = "EchoApk"
        // Runs inside the page: gets the Blob (captured at createObjectURL time, so a revoked URL still works; else fetch), then sends it in 768 KB chunks.
        private val JS = """function(u,t){var w=window,B=w.EchoAndroid;if(!B||!B.dlBegin)return;
function fail(m){try{B.dlFail(t,String(m))}catch(e){}}
try{
var bl=w.__echoBlobs&&w.__echoBlobs[u];
(bl?Promise.resolve(bl):fetch(u).then(function(r){if(!r.ok)throw new Error('HTTP '+r.status);return r.blob()})).then(function(b){
 var nm=w.__echoDlName||'';w.__echoDlName='';
 if(!B.dlBegin(t,nm,b.type||'',b.size))return;
 var C=786432,o=0;
 (function nx(){
  if(o>=b.size){B.dlEnd(t);return}
  var f=new FileReader();
  f.onload=function(){var s=String(f.result);if(!B.dlChunk(t,s.substring(s.indexOf(',')+1)))return;o+=C;setTimeout(nx,0)};
  f.onerror=function(){fail('read error')};
  f.readAsDataURL(b.slice(o,o+C))
 })()
}).catch(fail)
}catch(e){fail(e)}}"""

        /** Injected on every ECHO page load: remembers Blobs behind blob: URLs and the file name of the last <a download>. */
        val HOOK_JS = """(function(){try{var w=window;if(w.__echoDlHook)return;w.__echoDlHook=1;w.__echoBlobs={};
var cu=URL.createObjectURL,ru=URL.revokeObjectURL;
URL.createObjectURL=function(o){var u=cu.apply(URL,arguments);try{if(o&&typeof o.size==='number'&&typeof o.slice==='function')w.__echoBlobs[u]=o}catch(e){}return u};
URL.revokeObjectURL=function(u){setTimeout(function(){try{delete w.__echoBlobs[u]}catch(e){}},60000);return ru.apply(URL,arguments)};
var ac=HTMLAnchorElement.prototype.click;
HTMLAnchorElement.prototype.click=function(){try{if(this.hasAttribute('download'))w.__echoDlName=this.getAttribute('download')||''}catch(e){}return ac.apply(this,arguments)};
document.addEventListener('click',function(e){try{var a=e.target&&e.target.closest&&e.target.closest('a[download]');if(a)w.__echoDlName=a.getAttribute('download')||''}catch(x){}},true);
}catch(e){}})()"""
    }

    /** JS to run in the page for one download; registers its one-time token. */
    fun script(url: String, fallbackName: String, fallbackMime: String?): String {
        val t = UUID.randomUUID().toString()
        pending[t] = Pending(fallbackName, fallbackMime)
        return "($JS)(${JSONObject.quote(url)},${JSONObject.quote(t)})"
    }

    private fun clean(n: String): String =
        n.map { if (it.isISOControl() || "\\/:*?\"<>|".indexOf(it) >= 0) '_' else it }.joinToString("").trim().trim('.').ifEmpty { "echo-download" }

    private fun okMime(m: String?) = !m.isNullOrEmpty() && m != "application/octet-stream"

    fun begin(t: String, jsName: String?, jsMime: String?, size: Long): Boolean {
        val p = pending.remove(t) ?: return false
        try {
            if (size <= 0L) { say("Download failed: the file is empty."); return false }
            val mimes = listOf(jsMime, p.mime).map { it?.substringBefore(';')?.trim()?.lowercase() }
            var mime = mimes.firstOrNull { okMime(it) } ?: ""
            var name = clean(jsName?.takeIf { it.isNotBlank() } ?: p.name)
            if (jsName.isNullOrBlank()) {   // blob URLs carry no file name: a random id as name becomes a readable one
                val stem = name.substringBeforeLast('.', name); val ext = name.substringAfterLast('.', "")
                if (Regex("^[0-9a-fA-F-]{16,}$").matches(stem)) name = "echo-download" + if (ext.isNotEmpty() && ext != name) ".$ext" else ""
            }
            if (mime.isEmpty()) MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())?.let { mime = it }
            if (mime.isEmpty()) mime = "application/octet-stream"
            if (!name.contains('.')) MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { name += ".$it" }
            val id = ids.incrementAndGet()
            val isApk = apkTarget != null && (mime.contains("vnd.android.package-archive") || name.lowercase().endsWith(".apk"))
            if (isApk) {   // private temp file, never the public Downloads folder; no storage permission involved
                val now = System.currentTimeMillis()
                for ((k, v) in sessions.entries.toList()) if (v.apkFinal != null) {
                    if (now - v.touched > 60_000) { sessions.remove(k); discard(v); Log.w(TAG, "dropped stalled APK transfer ${v.name}") }
                    else throw ApkUpdater.ApkRefused("Another APK download is already in progress.")
                }
                if (!name.lowercase().endsWith(".apk")) name += ".apk"
                val fin = apkTarget!!(name, size)
                val part = File(fin.path + ".part")
                val a = Sess(id, fin.name, size, FileOutputStream(part), null, part, fin)
                sessions[t] = a
                if (ui == null) say("Downloading ${a.name}")
                progress(a, true); ui?.start(key(a), a.name, a.total)
                return true
            }
            val s: Sess
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS); put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw IllegalStateException("no uri")
                val out = ctx.contentResolver.openOutputStream(uri) ?: run { ctx.contentResolver.delete(uri, null, null); throw IllegalStateException("no stream") }
                s = Sess(id, name, size, out, uri, null)
            } else {   // Android 8-9: public Downloads folder, WRITE_EXTERNAL_STORAGE was asked before the download started
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS); dir.mkdirs()
                val stem = name.substringBeforeLast('.', name); val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
                var f = File(dir, name); var n = 1
                while (f.exists()) f = File(dir, "$stem ($n)$ext").also { n++ }
                s = Sess(id, f.name, size, FileOutputStream(f), null, f)
            }
            sessions[t] = s
            if (ui == null) say("Downloading ${s.name}")
            progress(s, true); ui?.start(key(s), s.name, s.total)
            return true
        } catch (e: ApkUpdater.ApkRefused) {
            Log.w(TAG, "APK transfer refused: ${e.message}"); say(e.message ?: "The APK download could not start."); return false
        } catch (e: Exception) {
            Log.e(TAG, "blob download could not start", e); say("Download could not start (${e.javaClass.simpleName})."); return false
        }
    }

    fun chunk(t: String, b64: String): Boolean {
        val s = sessions[t] ?: return false
        if (s.cancelled) return false
        try {
            s.touched = System.currentTimeMillis()
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            if (!s.checked) {
                s.checked = true
                val zip = s.apkFinal != null || s.name.lowercase().endsWith(".zip")   // an APK is a ZIP container too
                if (zip && !(bytes.size >= 2 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte())) { fail(t, if (s.apkFinal != null) "the file is not a valid APK" else "the file is not a valid ZIP"); return false }
            }
            if (s.written + bytes.size > s.total) { fail(t, "file size mismatch"); return false }
            s.out.write(bytes); s.written += bytes.size
            progress(s, false); ui?.progress(key(s), s.written, s.total)
            return true
        } catch (e: Exception) {
            if (s.cancelled) return false   // the write lost a race with the user's Cancel: expected, not an error
            Log.e(TAG, "chunk write failed", e)
            val full = e is IOException && (e.message ?: "").let { it.contains("ENOSPC") || it.contains("No space", true) }
            fail(t, if (full) "not enough storage space" else "could not write the file"); return false
        }
    }

    fun end(t: String) {
        val s = sessions.remove(t) ?: return
        try {
            s.out.flush(); s.out.close()
            if (s.written != s.total) { discard(s); failed(s, "incomplete file"); return }
            if (s.apkFinal != null && s.file != null) {   // APK: complete -> final private file -> ApkUpdater (check + package routing)
                if (s.apkFinal.exists() && !s.apkFinal.delete()) throw IOException("cannot replace ${s.apkFinal.name}")
                if (!s.file.renameTo(s.apkFinal)) throw IOException("cannot move the APK into place")
                try { nm.cancel(s.id) } catch (e: Exception) { Log.w(TAG, "notification cancel failed", e) }
                ui?.success(key(s), s.name, "Ready to install", s.total)
                onApk?.invoke(s.apkFinal)
                return
            }
            var shown = s.name
            if (s.uri != null) {
                ctx.contentResolver.update(s.uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                ctx.contentResolver.query(s.uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0)?.let { shown = it }
                }
            } else if (s.file != null) {
                shown = s.file.name
                val fname = s.file.name; val fsize = s.total
                MediaScannerConnection.scanFile(ctx, arrayOf(s.file.path), null) { _, u -> DownloadLog.add(ctx, fname, try { if (u != null) ctx.contentResolver.getType(u) else null } catch (e: Exception) { null }, fsize, u?.toString()) }   // the scanner hands back the content uri of the file
            }
            if (s.uri != null) DownloadLog.add(ctx, shown, try { ctx.contentResolver.getType(s.uri) } catch (e: Exception) { null }, s.total, s.uri.toString())
            try { nm.notify(s.id, notif("Download complete", shown, null, true)) } catch (e: Exception) {}
            if (ui != null) ui.success(key(s), shown, "Saved to Downloads", s.total) else say("Saved to Downloads: $shown")
        } catch (e: Exception) { Log.e(TAG, "could not finish saving", e); discard(s); failed(s, "could not finish saving") }
    }

    fun fail(t: String, why: String) {
        if (pending.remove(t) != null) { say("Download failed: $why"); return }
        val s = sessions.remove(t) ?: return
        discard(s); failed(s, why)
    }

    /**
     * The user pressed Cancel on the card [cardKey] ("b<id>"): stops only that transfer and removes its partial file. No failure notice.
     * Safe from any thread; a key that is no longer running (already finished or failed) does nothing.
     */
    fun cancel(cardKey: String) {
        val entry = sessions.entries.firstOrNull { key(it.value) == cardKey } ?: return
        if (!sessions.remove(entry.key, entry.value)) return
        val s = entry.value
        s.cancelled = true
        discard(s)
        try { nm.cancel(s.id) } catch (e: Exception) { Log.w(TAG, "notification cancel failed", e) }
        Log.i(TAG, "transfer cancelled by the user: ${s.name}")
    }

    private fun discard(s: Sess) {
        try { s.out.close() } catch (e: Exception) {}
        try { if (s.uri != null) ctx.contentResolver.delete(s.uri, null, null) else s.file?.delete() } catch (e: Exception) {}
    }

    private fun failed(s: Sess, why: String) {
        try { nm.notify(s.id, notif("Download failed", s.name, null, true)) } catch (e: Exception) {}
        if (ui != null) ui.failure(key(s), s.name, why) else say("Download failed: ${s.name} ($why)")
    }

    /** The page that was feeding the transfers is gone (reload / renderer crash / app closed): stop them and remove their half-written files. */
    fun abortAll(why: String) {
        pending.clear()
        for ((k, v) in sessions.entries.toList()) if (sessions.remove(k) != null) { discard(v); failed(v, why) }
    }

    private fun progress(s: Sess, force: Boolean) {
        val pct = (s.written * 100 / s.total).toInt()
        if (!force && pct == s.lastPct) return
        s.lastPct = pct
        try { nm.notify(s.id, notif("Downloading", s.name, pct, false)) } catch (e: Exception) {}
    }

    private fun notif(title: String, text: String, pct: Int?, finished: Boolean): Notification {
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "ECHO downloads", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(ctx, 0, Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(ctx, CHANNEL).setContentTitle(title).setContentText(text)
            .setSmallIcon(if (finished) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_sys_download)
            .setContentIntent(pi).setOnlyAlertOnce(true).setOngoing(!finished).setAutoCancel(finished)
            .apply { if (pct != null) setProgress(100, pct, false) }.build()
    }
}
