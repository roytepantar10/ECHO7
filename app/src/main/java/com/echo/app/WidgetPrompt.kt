package com.echo.app

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.ViewGroup
import android.view.Window
import android.webkit.WebView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "Add the Radio widget" popup: on the first Radio visit of a day (phone's local date), at most [MAX_SHOWS] times in total,
 * and never while a widget is already on the home screen.
 */
object WidgetPrompt {
    private const val PREFS = "echo"
    private const val KEY_DAY = "wp_day"
    private const val KEY_COUNT = "wp_count"
    private const val MAX_SHOWS = 2
    private var dialog: Dialog? = null

    private fun onRadio(url: String?) = url != null && Uri.parse(url).fragment?.substringBefore('?')?.trimEnd('/') == "/radio"
    private fun today() = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun due(a: Activity): Boolean {
        val p = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return p.getInt(KEY_COUNT, 0) < MAX_SHOWS && p.getString(KEY_DAY, null) != today() && !RadioWidget.added(a)
    }

    /** Called on every in-page navigation. */
    fun onRoute(a: Activity, web: WebView, allowed: () -> Boolean) {
        if (!onRadio(web.url) || !due(a)) return
        web.postDelayed({
            // hasWindowFocus() is false while another dialog is up (or the app is off screen): try again on a later visit
            if (dialog?.isShowing != true && !a.isFinishing && !a.isDestroyed && a.hasWindowFocus() && allowed() && onRadio(web.url) && due(a)) {
                try { show(a) } catch (e: Exception) { dialog = null }
            }
        }, 800)
    }

    private fun show(a: Activity) {
        fun dp(n: Int) = (n * a.resources.displayMetrics.density).toInt()
        fun text(t: String, sp: Float, color: String) = TextView(a).apply { text = t; textSize = sp; setTextColor(Color.parseColor(color)) }
        fun button(t: String, bg: String, fg: String) = Button(a).apply {
            text = t; isAllCaps = false; textSize = 15f; stateListAnimator = null; setTextColor(Color.parseColor(fg))
            setTypeface(typeface, Typeface.BOLD); background = GradientDrawable().apply { setColor(Color.parseColor(bg)) }
        }
        val d = Dialog(a)
        val card = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(22), dp(22), dp(14))
            background = GradientDrawable().apply { setColor(Color.parseColor("#0B0B0B")); setStroke(dp(1), Color.parseColor("#2B2B2B")) }
        }
        card.addView(text("ECHO Radio on your home screen", 21f, "#F2F2F2").apply { setTypeface(typeface, Typeface.BOLD) })
        card.addView(text("Add the widget to see what's playing without opening the app.", 14f, "#CCCCCC").apply { setPadding(0, dp(10), 0, 0) })
        card.addView(button("Add to Home screen", "#F2F2F2", "#0B0B0B").apply { setOnClickListener { d.dismiss(); pickWidget(a) } },
            LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(20) })
        card.addView(button("Later", "#0B0B0B", "#888888").apply { setOnClickListener { d.dismiss() } },
            LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(4) })
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setContentView(card)
        d.setOnDismissListener { dialog = null }
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(minOf((a.resources.displayMetrics.widthPixels * 0.88f).toInt(), dp(400)), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog = d
        d.show()
        val p = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.edit().putString(KEY_DAY, today()).putInt(KEY_COUNT, p.getInt(KEY_COUNT, 0) + 1).apply()
    }
}
