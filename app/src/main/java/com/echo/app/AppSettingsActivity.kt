package com.echo.app

import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.widget.Toast
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Native APP SETTINGS screen (opened from the website's Profile > Settings > APP SETTINGS through the EchoAndroid bridge).
 * ECHO's dark palette, same look as IconSettingsActivity. Every option is one [Item] in [items]: to add a new app option later,
 * add one line there (title, short description, what to do on tap). Nothing else needs to change.
 */
class AppSettingsActivity : Activity() {
    private class Item(val icon: Int, val title: String, val desc: String, val onTap: () -> Unit)

    private val items: List<Item> by lazy {
        listOf(
            Item(R.drawable.ic_set_icon, "App icon", "Change the ECHO icon on your phone") { startActivity(Intent(this, IconSettingsActivity::class.java)) },
            Item(R.drawable.ic_set_download, "Downloads", "Files you downloaded from ECHO") { startActivity(Intent(this, DownloadsActivity::class.java)) },
            Item(R.drawable.ic_set_widget, "Add widget", "Put ECHO Radio on your home screen") { pickWidget(this) }
            // New options go here, e.g. Item(R.drawable.ic_..., "Title", "Short description") { ... }
        )
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun tv(t: String, sp: Float, c: String) = TextView(this).apply {
        text = t; textSize = sp; setTextColor(Color.parseColor(c))
    }
    private fun round(c: String, r: Int) = GradientDrawable().apply { setColor(Color.parseColor(c)); cornerRadius = dp(r).toFloat() }
    private fun ripple(mask: GradientDrawable?) = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#1FFFFFFF")), null, mask)
    private fun icon(res: Int, c: String) = ImageView(this).apply { setImageResource(res); setColorFilter(Color.parseColor(c)) }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.statusBarColor = Color.parseColor(BG); window.navigationBarColor = Color.parseColor(BG)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(24)) }

        col.addView(icon(R.drawable.ic_set_back, "#F4F4F5").apply {
            setPadding(dp(12), dp(12), dp(12), dp(12)); contentDescription = "Back"
            background = ripple(round("#FFFFFF", 24)); setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = -dp(12) })

        col.addView(tv("Settings", 32f, "#F4F4F5").apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) },
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(16) })
        col.addView(tv("ECHO on this phone", 14f, "#8E8E93"), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })

        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = round("#161618", 20); clipToOutline = true }
        items.forEachIndexed { i, item ->
            if (i > 0) card.addView(View(this).apply { setBackgroundColor(Color.parseColor("#26262A")) },
                LinearLayout.LayoutParams(-1, maxOf(1, dp(1))).apply { marginStart = dp(70) })
            card.addView(row(item))
        }
        col.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(28) })

        val version = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { null }
        if (version != null) col.addView(tv("ECHO $version", 12f, "#5C5C61").apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(24) })

        setContentView(ScrollView(this).apply { setBackgroundColor(Color.parseColor(BG)); isFillViewport = true; addView(col) })
    }

    private fun row(item: Item) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(14), dp(14), dp(14)); minimumHeight = dp(72)
        isClickable = true; isFocusable = true
        background = ripple(round("#FFFFFF", 0))
        addView(icon(item.icon, "#FFB4A2").apply { setPadding(dp(9), dp(9), dp(9), dp(9)); background = round("#1AFFB4A2", 12) },
            LinearLayout.LayoutParams(dp(40), dp(40)))
        addView(LinearLayout(this@AppSettingsActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(tv(item.title, 16f, "#F4F4F5"))
            addView(tv(item.desc, 13f, "#8E8E93").apply { setPadding(0, dp(2), 0, 0) })
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14); marginEnd = dp(8) })
        addView(icon(R.drawable.ic_set_chevron, "#5C5C61"), LinearLayout.LayoutParams(dp(20), dp(20)))
        setOnClickListener { try { item.onTap() } catch (e: Exception) {} }
    }

    private companion object { const val BG = "#0B0B0C" }
}

/** Widget style picker, shared by Settings and the Radio widget popup. */
fun pickWidget(a: Activity) {
    val styles = listOf(
        "Classic" to RadioWidget::class.java, "Visualizer top" to RadioWidgetTop::class.java,
        "Title bottom" to RadioWidgetSide::class.java, "Mini (no visualizer)" to RadioWidgetMini::class.java,
        "Cute cat" to RadioWidgetCat::class.java)
    AlertDialog.Builder(a).setTitle("Choose a widget style")
        .setItems(styles.map { it.first }.toTypedArray()) { _, i ->
            val m = AppWidgetManager.getInstance(a)
            val asked = m.isRequestPinAppWidgetSupported && m.requestPinAppWidget(ComponentName(a, styles[i].second), null, null)
            if (!asked) Toast.makeText(a, "Long-press the home screen > Widgets > ECHO", Toast.LENGTH_LONG).show()
        }.show()
}
