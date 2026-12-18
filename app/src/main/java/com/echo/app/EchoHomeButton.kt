package com.echo.app

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Floating ECHO button, shown only while the WebView is on a site other than ECHO's own.
 * Tap = [onHome] (the activity loads ECHO's home). It can be dragged anywhere; the position is kept while the activity lives.
 * Added to the root FrameLayout above the WebView; it never intercepts touches outside its own 52dp circle.
 */
class EchoHomeButton(private val act: Activity, private val host: FrameLayout, private val onHome: () -> Unit) {
    private val touchSlop = ViewConfiguration.get(act).scaledTouchSlop
    private fun dp(n: Int) = (n * act.resources.displayMetrics.density).toInt()
    private var placed = false
    private var downX = 0f; private var downY = 0f; private var startX = 0f; private var startY = 0f; private var dragging = false

    private val btn = TextView(act).apply {
        text = "ECHO"; setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.parseColor("#F2F2F2")); gravity = Gravity.CENTER; includeFontPadding = false
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#1A1A1A")); setStroke(dp(2), Color.parseColor("#F2F2F2")) }
        elevation = dp(6).toFloat(); visibility = View.GONE
        contentDescription = "Back to ECHO home"
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = v.x; startY = v.y; dragging = false; v.parent?.requestDisallowInterceptTouchEvent(true); true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!dragging && (dx * dx + dy * dy) > touchSlop * touchSlop) dragging = true
                    if (dragging) { v.x = startX + dx; v.y = startY + dy; clamp() }
                    true
                }
                MotionEvent.ACTION_UP -> { if (!dragging) onHome(); dragging = false; true }
                MotionEvent.ACTION_CANCEL -> { dragging = false; true }
                else -> false
            }
        }
    }

    init { host.addView(btn, FrameLayout.LayoutParams(dp(52), dp(52))) }

    private fun clamp() {
        val w = host.width; val h = host.height
        if (w <= 0 || h <= 0) return
        val m = dp(8)
        btn.x = btn.x.coerceIn(m.toFloat(), (w - btn.width - m).toFloat().coerceAtLeast(m.toFloat()))
        btn.y = btn.y.coerceIn(m.toFloat(), (h - btn.height - m).toFloat().coerceAtLeast(m.toFloat()))
    }

    fun setVisible(show: Boolean) {
        if (show) {
            btn.visibility = View.VISIBLE
            if (!placed) {
                btn.post {
                    if (host.width > 0) { btn.x = (host.width - dp(52) - dp(16)).toFloat(); btn.y = (host.height - dp(52) - dp(96)).toFloat(); placed = true }
                }
            } else btn.post { clamp() }
            btn.bringToFront()
        } else btn.visibility = View.GONE
    }
}
