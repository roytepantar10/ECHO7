package com.echo.app

import android.app.Activity
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * APP SETTINGS > DOWNLOADS: every file ECHO saved to the phone's Downloads folder (see [DownloadLog]).
 * Tap a file to open it. "Remove" only takes it off this list, the file stays on the phone. A file deleted elsewhere is marked as no longer available.
 * ECHO's dark palette, same look as the other native screens.
 */
class DownloadsActivity : Activity() {
    private lateinit var col: LinearLayout
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun tv(t: String, sp: Float, c: String, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = sp; setTextColor(Color.parseColor(c))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_LONG).show()

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(40), dp(24), dp(32)) }
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0B0B0B")); isFillViewport = true; addView(col) })
    }

    override fun onResume() { super.onResume(); load() }

    /** Reads the list, checks off the main thread which files still exist, then draws it. */
    private fun load() {
        val entries = DownloadLog.all(this)
        Thread {
            val ok = entries.map { exists(it) }
            ui.post { if (!isFinishing && !isDestroyed) render(entries, ok) }
        }.start()
    }

    private fun exists(e: DownloadLog.Entry): Boolean {
        val u = e.uri ?: return false
        return try { contentResolver.openFileDescriptor(Uri.parse(u), "r")?.use { true } ?: false } catch (ex: Exception) { false }
    }

    private fun render(entries: List<DownloadLog.Entry>, ok: List<Boolean>) {
        col.removeAllViews()
        col.addView(tv("DOWNLOADS", 13f, "#F2F2F2", true).apply { letterSpacing = 0.25f })
        col.addView(tv("Files you downloaded from ECHO.", 13f, "#888888").apply { setPadding(0, dp(8), 0, dp(12)) })
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, dp(8))
            addView(chip("Open Downloads folder") { openFolder() })
            if (entries.isNotEmpty()) addView(chip("Clear list") { DownloadLog.clear(this@DownloadsActivity); load() }.apply { (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8) })
        })
        col.addView(line())
        if (entries.isEmpty()) {
            col.addView(tv("Nothing downloaded from ECHO yet.", 13f, "#888888").apply { setPadding(0, dp(24), 0, 0) })
            return
        }
        entries.forEachIndexed { i, e -> col.addView(row(e, ok[i])); col.addView(line()) }
        col.addView(tv("Removing a file from this list does not delete it from your phone.", 11f, "#666666").apply { setPadding(0, dp(20), 0, 0) })
    }

    private fun chip(t: String, onTap: () -> Unit) = tv(t, 12f, "#F2F2F2").apply {
        setPadding(dp(14), dp(9), dp(14), dp(9))
        background = GradientDrawable().apply { setColor(Color.parseColor("#1A1A1A")); cornerRadius = dp(14).toFloat(); setStroke(1, Color.parseColor("#2B2B2B")) }
        layoutParams = LinearLayout.LayoutParams(-2, -2)
        isClickable = true; setOnClickListener { onTap() }
    }

    private fun line() = View(this).apply { setBackgroundColor(Color.parseColor("#2B2B2B")); layoutParams = LinearLayout.LayoutParams(-1, 1) }

    private fun row(e: DownloadLog.Entry, available: Boolean) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), dp(14), dp(4), dp(14)); minimumHeight = dp(64)
        isClickable = available; isFocusable = available
        background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), ColorDrawable(Color.TRANSPARENT), null)
        val ext = e.name.substringAfterLast('.', "").uppercase(Locale.US).take(4).ifEmpty { "FILE" }
        addView(tv(ext, 10f, if (available) "#F2F2F2" else "#666666", true).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { setColor(Color.parseColor("#1A1A1A")); cornerRadius = dp(10).toFloat(); setStroke(1, Color.parseColor("#2B2B2B")) }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        addView(LinearLayout(this@DownloadsActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(tv(e.name, 14f, if (available) "#F2F2F2" else "#888888", true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.MIDDLE })
            val meta = listOfNotNull(sizeText(e.size), DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(e.time))).joinToString("  \u2022  ")
            addView(tv(if (available) meta else "File no longer available", 12f, if (available) "#888888" else "#FF6B6B").apply { setPadding(0, dp(4), 0, 0) })
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(14); rightMargin = dp(8) })
        addView(tv("Remove", 12f, "#888888").apply {
            setPadding(dp(10), dp(10), dp(10), dp(10)); isClickable = true
            setOnClickListener { DownloadLog.remove(this@DownloadsActivity, e.id); load() }
        })
        if (available) setOnClickListener { open(e) }
    }

    private fun sizeText(b: Long): String? {
        if (b <= 0L) return null
        val kb = 1024.0; val mb = kb * 1024; val gb = mb * 1024
        return when { b >= gb -> String.format(Locale.US, "%.2f GB", b / gb); b >= mb -> String.format(Locale.US, "%.1f MB", b / mb); b >= kb -> String.format(Locale.US, "%.0f KB", b / kb); else -> "$b B" }
    }

    private fun open(e: DownloadLog.Entry) {
        val u = Uri.parse(e.uri ?: return)
        val type = e.mime ?: (try { contentResolver.getType(u) } catch (ex: Exception) { null }) ?: "*/*"
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(u, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
        } catch (ex: ActivityNotFoundException) { toast("No app on this phone can open this file.") }
        catch (ex: Exception) { toast("This file could not be opened. Try the Downloads folder.") }
    }

    private fun openFolder() {
        try { startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (ex: Exception) { toast("The Downloads folder could not be opened.") }
    }
}
