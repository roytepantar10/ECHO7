package com.echo.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Native APP SETTINGS screen (opened from the website's Profile > Settings > APP SETTINGS through the EchoAndroid bridge).
 * ECHO's dark palette, same look as IconSettingsActivity. Every option is one [Item] in [items]: to add a new app option later,
 * add one line there (title, short description, what to do on tap). Nothing else needs to change.
 */
class AppSettingsActivity : Activity() {
    private class Item(val title: String, val desc: String, val onTap: () -> Unit)

    private val items: List<Item> by lazy {
        listOf(
            Item("APP ICON", "Change the ECHO icon on your phone") { startActivity(Intent(this, IconSettingsActivity::class.java)) },
            Item("DOWNLOADS", "Files you downloaded from ECHO") { startActivity(Intent(this, DownloadsActivity::class.java)) }
            // New options go here, e.g. Item("TITLE", "Short description") { ... }
        )
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun tv(t: String, sp: Float, c: String, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = sp; setTextColor(Color.parseColor(c))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(40), dp(24), dp(32)) }
        col.addView(tv("APP SETTINGS", 13f, "#F2F2F2", true).apply { letterSpacing = 0.25f })
        col.addView(tv("Options for the ECHO app on this phone.", 13f, "#888888").apply { setPadding(0, dp(8), 0, dp(12)) })
        col.addView(line())
        items.forEach { item -> col.addView(row(item)); col.addView(line()) }
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0B0B0B")); isFillViewport = true; addView(col) })
    }

    private fun line() = View(this).apply {
        setBackgroundColor(Color.parseColor("#2B2B2B"))
        layoutParams = LinearLayout.LayoutParams(-1, 1)
    }

    private fun row(item: Item) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), dp(16), dp(4), dp(16)); minimumHeight = dp(64)
        isClickable = true; isFocusable = true
        background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), ColorDrawable(Color.TRANSPARENT), null)
        addView(LinearLayout(this@AppSettingsActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(tv(item.title, 14f, "#F2F2F2", true).apply { letterSpacing = 0.1f })
            addView(tv(item.desc, 12f, "#888888").apply { setPadding(0, dp(4), 0, 0) })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(tv("\u203A", 24f, "#888888"))
        setOnClickListener { try { item.onTap() } catch (e: Exception) {} }
    }
}
