package com.echo.app

import android.animation.ValueAnimator
import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/**
 * Small in-app download progress cards, drawn over the WebView at the bottom of the screen (ECHO's dark palette, no libraries).
 * One card per download: file name, percentage, "done / total" size, a smoothly animated bar and a short success / failure state.
 * Every public method is safe to call from any thread (it hops to the main thread); a finished card hides itself after a few seconds.
 * Keys are free-form and unique per download ("b<id>" blob, "d<id>" DownloadManager, "a<id>" APK).
 */
class DownloadOverlay(private val act: Activity, host: FrameLayout) {
    companion object {
        private const val BG = "#1A1A1A"; private const val LINE = "#2B2B2B"; private const val TEXT = "#F2F2F2"
        private const val MUTED = "#888888"; private const val ERR = "#FF6B6B"
        private const val MAX_CARDS = 3
        private const val OK_MS = 3500L; private const val ERR_MS = 6000L
        private const val KB = 1L shl 10; private const val MB = 1L shl 20; private const val GB = 1L shl 30

        private fun unit(b: Long) = when { b >= GB -> GB; b >= MB -> MB; else -> KB }
        private fun unitName(u: Long) = when (u) { GB -> "GB"; MB -> "MB"; else -> "KB" }
        private fun num(b: Long, u: Long) = String.format(Locale.US, when (u) { GB -> "%.2f"; MB -> "%.1f"; else -> "%.0f" }, b.toDouble() / u)

        /** "12.3 / 45.6 MB", or just "12.3 MB" while the total is unknown. */
        fun sizeLine(done: Long, total: Long): String {
            if (total <= 0L) { val u = unit(done); return num(done, u) + " " + unitName(u) }
            val u = unit(total)
            return num(done.coerceIn(0L, total), u) + " / " + num(total, u) + " " + unitName(u)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val cards = LinkedHashMap<String, Card>()   // main thread only
    private fun dp(n: Int) = (n * act.resources.displayMetrics.density)
    private fun px(n: Int) = dp(n).toInt()

    private val container = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL; clipChildren = false; elevation = dp(8)
        layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(px(12), 0, px(12), px(16)) }
    }

    init { host.addView(container) }   // added last = drawn above the WebView

    // ---------------- public API (any thread) ----------------
    /** Shows a card for a new download. total <= 0 = size unknown (bar runs in "busy" mode). */
    fun start(key: String, name: String, total: Long) = post { val c = card(key, name); show(c, 0L, total, null) }

    fun progress(key: String, done: Long, total: Long, note: String? = null) = post {
        val c = cards[key] ?: return@post
        if (!c.finished) show(c, done, total, note)
    }

    /** [bytes] = final size if known (> 0). */
    fun success(key: String, name: String, note: String = "Saved to Downloads", bytes: Long = -1L) = post {
        val c = card(key, name)
        if (c.finished) return@post
        c.finished = true; c.ok = true
        c.bar.setTarget(1f); c.pct.text = "\u2713"; c.pct.setTextColor(Color.parseColor(TEXT))
        if (bytes > 0) c.size.text = sizeLine(bytes, bytes)
        c.state.text = note; c.state.setTextColor(Color.parseColor(TEXT))
        autoHide(c, OK_MS)
    }

    fun failure(key: String, name: String, why: String) = post {
        val c = card(key, name)
        if (c.finished) return@post
        c.finished = true; c.ok = false
        c.bar.setFillColor(Color.parseColor(ERR)); c.bar.setIdle()
        c.pct.text = "\u2715"; c.pct.setTextColor(Color.parseColor(ERR))
        c.state.text = why.replaceFirstChar { it.uppercase() }; c.state.setTextColor(Color.parseColor(ERR))
        autoHide(c, ERR_MS)
    }

    fun dismiss(key: String) = post { cards[key]?.let { remove(it) } }

    // ---------------- internals (main thread) ----------------
    private fun post(r: () -> Unit) { main.post { if (!act.isFinishing && !act.isDestroyed) try { r() } catch (e: Exception) { android.util.Log.w("EchoDl", "overlay", e) } } }

    private fun show(c: Card, done: Long, total: Long, note: String?) {
        if (total > 0L) {
            val f = (done.toFloat() / total).coerceIn(0f, 1f)
            c.bar.setTarget(f); c.pct.text = "${(f * 100).toInt()}%"
        } else { c.bar.setBusy(); c.pct.text = "" }
        c.size.text = if (total <= 0L && done <= 0L) "Starting\u2026" else sizeLine(done, total)
        c.state.text = note ?: ""; c.state.setTextColor(Color.parseColor(MUTED))
    }

    private fun card(key: String, name: String): Card {
        cards[key]?.let { it.name.text = name; return it }
        while (cards.size >= MAX_CARDS) remove(cards.values.firstOrNull { it.finished } ?: cards.values.first())
        val c = Card(key, name)
        cards[key] = c
        container.addView(c.view)
        c.view.alpha = 0f; c.view.translationY = dp(24)
        c.view.animate().alpha(1f).translationY(0f).setDuration(220).start()
        return c
    }

    private fun autoHide(c: Card, ms: Long) { c.hide?.let { main.removeCallbacks(it) }; c.hide = Runnable { remove(c) }.also { main.postDelayed(it, ms) } }

    private fun remove(c: Card) {
        if (cards[c.key] !== c) return
        cards.remove(c.key)
        c.hide?.let { main.removeCallbacks(it) }
        c.bar.stop()
        c.view.animate().alpha(0f).translationY(dp(12)).setDuration(200).withEndAction { container.removeView(c.view) }.start()
    }

    private inner class Card(val key: String, nm: String) {
        var finished = false; var ok = false; var hide: Runnable? = null
        private fun t(sp: Float, color: String, bold: Boolean = false) = TextView(act).apply {
            textSize = sp; setTextColor(Color.parseColor(color)); includeFontPadding = false
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }
        val name = t(14f, TEXT, true).apply { text = nm; maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }
        val pct = t(13f, TEXT, true).apply { gravity = Gravity.END; setPadding(px(12), 0, 0, 0) }
        val bar = BarView(act)
        val size = t(12f, MUTED)
        val state = t(12f, MUTED).apply { gravity = Gravity.END; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(px(12), 0, 0, 0) }
        val view = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(16), px(14), px(16), px(14))
            background = GradientDrawable().apply { setColor(Color.parseColor(BG)); cornerRadius = dp(14); setStroke(1.coerceAtLeast(px(1)), Color.parseColor(LINE)) }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8) }
            addView(LinearLayout(act).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(name, LinearLayout.LayoutParams(0, -2, 1f)); addView(pct, LinearLayout.LayoutParams(-2, -2))
            }, LinearLayout.LayoutParams(-1, -2))
            addView(bar, LinearLayout.LayoutParams(-1, px(4)).apply { topMargin = px(10); bottomMargin = px(8) })
            addView(LinearLayout(act).apply {
                addView(size, LinearLayout.LayoutParams(-2, -2)); addView(state, LinearLayout.LayoutParams(0, -2, 1f))
            }, LinearLayout.LayoutParams(-1, -2))
            setOnClickListener {
                if (!finished) return@setOnClickListener
                if (ok) try { act.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {}
                remove(this@Card)
            }
        }
    }

    /** Thin rounded bar. The fill glides to each new value; with an unknown size a short segment sweeps along instead. */
    private class BarView(ctx: Context) : View(ctx) {
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(LINE) }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(TEXT) }
        private val r = RectF()
        private var shown = 0f; private var phase = 0f; private var busy = false
        private var glide: ValueAnimator? = null; private var sweep: ValueAnimator? = null

        fun setFillColor(c: Int) { fill.color = c; invalidate() }
        fun setTarget(f: Float) {
            stopSweep()
            glide?.cancel()
            val from = shown
            if (f <= from) { shown = f; invalidate(); return }
            glide = ValueAnimator.ofFloat(from, f).apply {
                duration = 350; interpolator = DecelerateInterpolator()
                addUpdateListener { shown = it.animatedValue as Float; invalidate() }; start()
            }
        }
        fun setBusy() {
            if (busy) return
            busy = true; glide?.cancel()
            sweep = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1100; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
                addUpdateListener { phase = it.animatedValue as Float; invalidate() }; start()
            }
        }
        fun setIdle() { stopSweep(); glide?.cancel(); invalidate() }
        fun stop() { stopSweep(); glide?.cancel() }
        private fun stopSweep() { sweep?.cancel(); sweep = null; if (busy) { busy = false; invalidate() } }
        override fun onDetachedFromWindow() { stop(); super.onDetachedFromWindow() }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat(); val rad = h / 2f
            r.set(0f, 0f, w, h); c.drawRoundRect(r, rad, rad, track)
            if (busy) {
                val seg = w * 0.3f; val x = -seg + phase * (w + seg)
                r.set(x.coerceAtLeast(0f), 0f, (x + seg).coerceAtMost(w), h)
            } else r.set(0f, 0f, w * shown, h)
            if (r.right > r.left) c.drawRoundRect(r, rad, rad, fill)
        }
    }
}
