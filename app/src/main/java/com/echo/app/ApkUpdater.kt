package com.echo.app

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.webkit.CookieManager
import android.widget.Toast
import java.io.File
import java.security.MessageDigest

/**
 * In-app ECHO update: download the APK from the ECHO site, check it is a real, newer, same-package, same-signature ECHO build,
 * then hand it to Android's PackageInstaller (native "Update" screen). Never uninstalls, never clears data, never installs a second copy.
 */
class ApkUpdater(private val act: Activity) {
    companion object {
        const val REQ_UNKNOWN_SOURCES = 7
        private const val ACTION_RESULT = "com.echo.app.APK_INSTALL_RESULT"
        private const val FILE_NAME = "ECHO-update.apk"
    }

    private var dlId = -1L
    private var pendingFile: File? = null
    private var registered = false

    // System broadcast (download finished): must be exported to be delivered.
    private val dlReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            val id = i?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: -1L
            if (id >= 0 && id == dlId) { dlId = -1L; onDownloaded(id) }
        }
    }
    // Install result: NOT exported, so only this app's own PendingIntent can reach it (it carries an Intent we launch).
    private val resultReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { if (i != null) onInstallStatus(i) }
    }

    fun register() {
        if (registered) return
        registered = true
        val f1 = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        val f2 = IntentFilter(ACTION_RESULT)
        if (Build.VERSION.SDK_INT >= 33) {
            act.registerReceiver(dlReceiver, f1, Context.RECEIVER_EXPORTED)
            act.registerReceiver(resultReceiver, f2, Context.RECEIVER_NOT_EXPORTED)
        } else { act.registerReceiver(dlReceiver, f1); act.registerReceiver(resultReceiver, f2) }
    }

    fun unregister() {
        if (!registered) return
        registered = false
        try { act.unregisterReceiver(dlReceiver) } catch (e: Exception) {}
        try { act.unregisterReceiver(resultReceiver) } catch (e: Exception) {}
    }

    private fun toast(m: String) { Toast.makeText(act, m, Toast.LENGTH_LONG).show() }

    private fun fail(m: String) {
        if (act.isFinishing || act.isDestroyed) { toast(m); return }
        AlertDialog.Builder(act).setTitle("ECHO update").setMessage(m).setPositiveButton("OK", null).show()
    }

    // ---------------- 1. Download ----------------
    fun download(url: String, ua: String?, referer: String?) {
        try {
            val dir = act.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: run { fail("Storage is not available, so the update cannot be downloaded."); return }
            File(dir, FILE_NAME).delete()   // never reuse a stale / partial file
            val req = DownloadManager.Request(Uri.parse(url))
            CookieManager.getInstance().getCookie(url)?.let { req.addRequestHeader("Cookie", it) }
            ua?.takeIf { it.isNotBlank() }?.let { req.addRequestHeader("User-Agent", it) }
            referer?.let { req.addRequestHeader("Referer", it) }
            req.setTitle("ECHO update"); req.setDescription("ECHO")
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            req.setDestinationInExternalFilesDir(act, Environment.DIRECTORY_DOWNLOADS, FILE_NAME)   // app-private: no storage permission needed
            dlId = act.getSystemService(DownloadManager::class.java).enqueue(req)
            toast("Downloading the ECHO update…")
        } catch (e: Exception) { fail("The update download could not start. Please try again.") }
    }

    private fun onDownloaded(id: Long) {
        try {
            act.getSystemService(DownloadManager::class.java).query(DownloadManager.Query().setFilterById(id))?.use { c ->
                if (!c.moveToFirst()) { fail("The update download was not found. Please try again."); return }
                val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                if (status != DownloadManager.STATUS_SUCCESSFUL) {
                    val reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    fail("The update download failed (${if (reason in 400..599) "server error $reason" else "code $reason"}). Check your connection and try again.")
                    return
                }
                val path = Uri.parse(c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))).path
                val file = if (path != null) File(path) else null
                val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                if (file == null || !file.exists() || file.length() == 0L || (total > 0 && file.length() != total)) {
                    file?.delete(); fail("The downloaded update is incomplete. Please download it again."); return
                }
                begin(file)
            }
        } catch (e: Exception) { fail("The update could not be checked. Please download it again.") }
    }

    // ---------------- 2. Verify (before Android's installer is ever shown) ----------------
    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Suppress("DEPRECATION")
    private fun signerSet(info: PackageInfo): Set<String>? =
        if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners?.map { sha256(it.toByteArray()) }?.toSet()
        else info.signatures?.map { sha256(it.toByteArray()) }?.toSet()

    @Suppress("DEPRECATION")
    private fun signerHistory(info: PackageInfo): Set<String> =
        if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.signingCertificateHistory?.map { sha256(it.toByteArray()) }?.toSet() ?: emptySet() else emptySet()

    @Suppress("DEPRECATION")
    private fun versionCodeOf(i: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) i.longVersionCode else i.versionCode.toLong()

    /** null = safe to install; otherwise the user-facing reason it must not be offered. */
    private fun verify(file: File): String? {
        val pm = act.packageManager
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val arch = try { pm.getPackageArchiveInfo(file.path, flags) } catch (e: Exception) { null }
            ?: return "The downloaded file is not a valid APK (incomplete or corrupted). Please download it again."
        if (arch.packageName != act.packageName) return "This file is not an ECHO update (package ${arch.packageName}). Nothing was changed."
        val inst = try { pm.getPackageInfo(act.packageName, flags) } catch (e: Exception) { return "The installed ECHO could not be checked. Nothing was changed." }
        val newCode = versionCodeOf(arch); val oldCode = versionCodeOf(inst)
        if (newCode <= oldCode) return "You already have this version or a newer one (installed ${inst.versionName}, downloaded ${arch.versionName}). Nothing was changed."
        val a = signerSet(arch)
        val b = signerSet(inst)
        if (a.isNullOrEmpty()) return "The downloaded update is not properly signed. It was not installed."
        if (b.isNullOrEmpty()) return null   // installed signer unreadable: let Android decide
        val same = a == b || b.any { it in signerHistory(arch) }
        if (!same) return "This update is signed with a different key than the ECHO installed on your phone, so Android would refuse it. Nothing was changed and your data is safe. Please contact the ECHO admin."
        return null
    }

    // ---------------- 3. Install (native Update screen) ----------------
    private fun begin(file: File) {
        val err = verify(file)
        if (err != null) { file.delete(); fail(err); return }
        if (!act.packageManager.canRequestPackageInstalls()) {
            pendingFile = file
            AlertDialog.Builder(act).setTitle("ECHO update")
                .setMessage("To install the update, allow ECHO to install apps: turn on \"Allow from this source\", then come back.")
                .setPositiveButton("Open settings") { _, _ ->
                    try { act.startActivityForResult(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${act.packageName}")), REQ_UNKNOWN_SOURCES) }
                    catch (e: Exception) { fail("Could not open the settings screen. Allow installs for ECHO in your phone settings, then download the update again.") }
                }
                .setNegativeButton("Cancel") { _, _ -> pendingFile = null }.show()
            return
        }
        install(file)
    }

    fun onSettingsReturn() {
        val f = pendingFile; pendingFile = null
        if (f == null) return
        if (f.exists() && act.packageManager.canRequestPackageInstalls()) begin(f)
        else toast("Install permission was not allowed, so the update was not installed.")
    }

    private fun install(file: File) {
        try {
            val installer = act.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(act.packageName) }
            val id = installer.createSession(params)
            installer.openSession(id).use { s ->
                file.inputStream().use { ins -> s.openWrite("echo.apk", 0, file.length()).use { out -> ins.copyTo(out); s.fsync(out) } }
                val pi = PendingIntent.getBroadcast(act, id, Intent(ACTION_RESULT).setPackage(act.packageName),
                    if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_UPDATE_CURRENT)
                s.commit(pi.intentSender)
            }
        } catch (e: Exception) { fail("The update could not be started (${e.javaClass.simpleName}). Nothing was changed.") }
    }

    private fun onInstallStatus(i: Intent) {
        val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val detail = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                try { if (confirm != null) act.startActivity(confirm) else fail("Android did not show its install screen.") }
                catch (e: Exception) { fail("Android's install screen could not be opened. Please try the update again.") }
            }
            PackageInstaller.STATUS_SUCCESS -> toast("ECHO is updated.")
            PackageInstaller.STATUS_FAILURE_ABORTED -> toast("Update cancelled. ECHO was not changed.")
            PackageInstaller.STATUS_FAILURE_CONFLICT -> fail("Android refused the update: it conflicts with the installed ECHO (different signature or version). Your data was not touched. Please contact the ECHO admin.")
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> fail("This update is not compatible with your phone.")
            PackageInstaller.STATUS_FAILURE_STORAGE -> fail("Not enough storage space to install the update. Free some space and try again.")
            PackageInstaller.STATUS_FAILURE_BLOCKED -> fail("The installation was blocked by your phone or a security app.")
            PackageInstaller.STATUS_FAILURE_INVALID -> fail("Android says the update file is invalid. Please download it again.")
            else -> fail("The update failed${if (detail.isNullOrBlank()) "" else " ($detail)"}. ECHO was not changed.")
        }
    }
}
