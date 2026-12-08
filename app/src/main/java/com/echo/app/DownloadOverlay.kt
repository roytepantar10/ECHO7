package com.echo.app

import android.animation.ValueAnimator
import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.hypot

/**
 * In-app download progress for every download the app runs (DownloadManager, blob/data transfers, APKs). ECHO's dark palette, no libraries.
 *
 * Two presentations of the same downloads:
 *  - expanded panel (bottom of the screen): one card per download with name, bar, size and a button: "Cancel" while it runs, "Dismiss" once it ended.
 *    A minimize button sits in the panel's header.
 *  - minimized: the panel morphs into a small circular button that can be dragged anywhere on screen. Its ring shows the real progress of the
 *    running downloads (known sizes added together; a spinning ring while no size is known yet), with a % badge and a count when several run.
 *    Tapping it morphs the panel back, showing the latest numbers.
 * The button exists only while the panel is minimized and a card exists, so it disappears with the last card: nothing stays after completion.
 * Cancel calls [onCancel] with the card's key; the owner stops that one transfer and removes its partial file. Minimizing never touches a transfer.
 * Public methods may be called from any thread (they hop to the main thread). Keys: "b<id>" blob, "d<id>" DownloadManager, "a<id>" APK.
 */
class DownloadOverlay(private val act: Activity, private val host: FrameLayout, private val onCancel: (String) -> Unit) {
    companion object {
        private const val BG = "#1A1A1A"; private const val LINE = "#2B2B2B"; private const val TEXT = "#F2F2F2"
        private const val MUTED = "#888888"; private const val ERR = "#FF6B6B"
        private const val MAX_CARDS = 3
        private const val OK_MS = 3500L; private const val ERR_MS = 6000L; private const val CANCEL_MS = 2000L
        private const val MORPH_MS = 260L
        private const val BUBBLE_DP = 60; private const val EDGE_DP = 16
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

    private enum class Status { RUNNING, OK, FAILED, CANCELLED }

    private val main = Handler(Looper.getMainLooper())
    private val cards = LinkedHashMap<String, Card>()   // main thread only; start order
    private val touchSlop = ViewConfiguration.get(act).scaledTouchSlop
    private var minimized = false          // the user minimized the panel; a later download also appears as the button until the user expands it
    private var panelOutro = false         // the panel is fading out because its last card went away
    private var bubbleShown = false
    private var bubblePlaced = false       // the bubble has a position (kept while the activity lives, clamped on rotation)
    private var dragDownX = 0f; private var dragDownY = 0f; private var dragStartX = 0f; private var dragStartY = 0f; private var dragging = false
    private fun dp(n: Int) = (n * act.resources.displayMetrics.density)
    private fun px(n: Int) = dp(n).toInt()
    private val bubblePx: Int get() = px(BUBBLE_DP)

    private val header = LinearLayout(act).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(px(4), 0, px(4), px(8))
        addView(TextView(act).apply {
            text = "Downloads"; textSize = 13f; setTextColor(Color.parseColor(TEXT)); includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(MinimizeGlyph(act).apply { setOnClickListener { minimize() } }, LinearLayout.LayoutParams(px(32), px(32)))
    }
    private val list = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
    private val panel = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL; clipChildren = false; elevation = dp(8); visibility = View.GONE
        addView(header, LinearLayout.LayoutParams(-1, -2))
        addView(list, LinearLayout.LayoutParams(-1, -2))
        layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(px(12), 0, px(12), px(16)) }
    }
    private val bubble = RingView(act).apply {
        visibility = View.GONE; alpha = 0f; elevation = dp(10); contentDescription = "Downloads"
        layoutParams = FrameLayout.LayoutParams(px(BUBBLE_DP), px(BUBBLE_DP), Gravity.TOP or Gravity.START)
    }

    init {
        host.addView(panel)    // added after the WebView and the connect screen, so drawn above them
        host.addView(bubble)
        bubble.setOnTouchListener { v, e -> onBubbleTouch(v, e) }
        host.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> keepBubbleOnScreen() }
    }

    // ---------------- public API (any thread) ----------------
    /** Shows a card for a new download. total <= 0 = size unknown (bar runs in "busy" mode). */
    fun start(key: String, name: String, total: Long) = post { val c = card(key, name); if (!c.finished) show(c, 0L, total, null) }

    fun progress(key: String, done: Long, total: Long, note: String? = null) = post {
        val c = cards[key] ?: return@post
        if (!c.finished) show(c, done, total, note)
    }

    /** [bytes] = final size if known (> 0). */
    fun success(key: String, name: String, note: String = "Saved to Downloads", bytes: Long = -1L) = post {
        val c = card(key, name)
        if (c.finished) return@post
        c.status = Status.OK
        if (bytes > 0L) { c.done = bytes; c.total = bytes; c.size.text = sizeLine(bytes, bytes) }
        c.bar.setTarget(1f); c.pct.text = "✓"; c.pct.setTextColor(Color.parseColor(TEXT))
        c.state.text = note; c.state.setTextColor(Color.parseColor(TEXT))
        c.action.text = "Dismiss"
        autoHide(c, OK_MS); changed()
    }

    fun failure(key: String, name: String, why: String) = post {
        val c = card(key, name)
        if (c.finished) return@post
        c.status = Status.FAILED
        c.bar.setFillColor(Color.parseColor(ERR)); c.bar.setIdle()
        c.pct.text = "✕"; c.pct.setTextColor(Color.parseColor(ERR))
        c.state.text = why.replaceFirstChar { it.uppercase() }; c.state.setTextColor(Color.parseColor(ERR))
        c.action.text = "Dismiss"
        autoHide(c, ERR_MS); changed()
    }

    /** Removes a card: at once if its download is still running (the owner decides what happens to it), after a short moment if it already ended. */
    fun dismiss(key: String) = post { cards[key]?.let { if (it.finished) autoHide(it, 1200L) else remove(it) } }

    // ---------------- internals (main thread) ----------------
    private fun post(r: () -> Unit) { main.post { if (!act.isFinishing && !act.isDestroyed) try { r() } catch (e: Exception) { Log.w("EchoDl", "overlay", e) } } }

    private fun show(c: Card, done: Long, total: Long, note: String?) {
        c.done = done; c.total = total
        if (total > 0L) {
            val f = (done.toFloat() / total).coerceIn(0f, 1f)
            c.bar.setTarget(f); c.pct.text = "${(f * 100).toInt()}%"
        } else { c.bar.setBusy(); c.pct.text = "" }
        c.size.text = if (total <= 0L && done <= 0L) "Starting…" else sizeLine(done, total)
        c.state.text = note ?: ""; c.state.setTextColor(Color.parseColor(MUTED))
        changed()
    }

    /** The user pressed Cancel: the owner stops the transfer (its partial file is removed there); the card reports it at once. */
    private fun cancelTapped(c: Card) {
        if (c.finished || cards[c.key] !== c) return
        try { onCancel(c.key) } catch (e: Exception) { Log.w("EchoDl", "cancel failed", e) }
        c.status = Status.CANCELLED
        c.bar.setFillColor(Color.parseColor(MUTED)); c.bar.setIdle()
        c.pct.text = ""
        c.state.text = "Cancelled"; c.state.setTextColor(Color.parseColor(MUTED))
        c.action.text = "Dismiss"
        autoHide(c, CANCEL_MS); changed()
    }

    private fun card(key: String, name: String): Card {
        cards[key]?.let { it.name.text = name; return it }
        while (cards.size >= MAX_CARDS) { val old = cards.values.firstOrNull { it.finished } ?: break; remove(old) }   // only finished cards make room
        val c = Card(key, name)
        cards[key] = c
        list.addView(c.view)
        c.view.alpha = 0f; c.view.translationY = dp(24)
        c.view.animate().alpha(1f).translationY(0f).setDuration(220).start()
        changed()
        return c
    }

    private fun changed() { refreshBubble(); syncPanel() }

    private fun autoHide(c: Card, ms: Long) { c.hide?.let { main.removeCallbacks(it) }; c.hide = Runnable { remove(c) }.also { main.postDelayed(it, ms) } }

    private fun remove(c: Card) {
        if (cards[c.key] !== c) return
        cards.remove(c.key)
        c.hide?.let { main.removeCallbacks(it) }
        c.bar.stop()
        c.view.animate().alpha(0f).translationY(dp(12)).setDuration(200).withEndAction { list.removeView(c.view) }.start()
        changed()
    }

    // ---------------- expanded panel <-> minimized button ----------------
    /** Shows / hides the panel for the expanded state. While minimized, minimize() and expand() animate it themselves. */
    private fun syncPanel() {
        if (minimized) return
        if (cards.isNotEmpty()) {
            if (panel.visibility != View.VISIBLE) {
                panel.animate().cancel()
                panel.visibility = View.VISIBLE; panel.alpha = 0f; panel.translationY = dp(24)
                panel.animate().alpha(1f).translationY(0f).setDuration(220).start()
            } else if (panelOutro) {   // a card arrived while the panel was fading out: bring it back
                panelOutro = false
                panel.animate().cancel(); panel.animate().alpha(1f).translationY(0f).setDuration(160).start()
            }
        } else if (panel.visibility == View.VISIBLE && !panelOutro) {
            panelOutro = true
            panel.animate().alpha(0f).translationY(dp(12)).setDuration(200).withEndAction {
                if (panelOutro) { panelOutro = false; panel.visibility = View.INVISIBLE }
            }.start()
        }
    }

    /** Morphs the whole panel into the circular button: the panel shrinks and slides onto the button's place while the button grows out of it. */
    private fun minimize() {
        if (minimized || cards.isEmpty()) return
        minimized = true
        ensureBubblePlaced()
        panelOutro = false
        panel.animate().cancel()
        if (panel.visibility == View.VISIBLE) {
            val dx = toBubbleDx(); val dy = toBubbleDy(); val s = scaleToBubble()
            panel.animate().translationX(dx).translationY(dy).scaleX(s).scaleY(s).alpha(0f)
                .setDuration(MORPH_MS).setInterpolator(AccelerateInterpolator())
                .withEndAction { if (minimized) { panel.visibility = View.INVISIBLE; resetPanel() } }.start()   // INVISIBLE: still laid out, so the next morph aims right
        }
        refreshBubble()
    }

    /** Morphs the button back into the full panel, which shows the latest numbers (the cards kept updating while minimized). */
    private fun expand() {
        if (!minimized) return
        minimized = false
        ensureBubblePlaced()
        panelOutro = false
        panel.animate().cancel()
        val dx = toBubbleDx(); val dy = toBubbleDy(); val s = scaleToBubble()
        panel.visibility = View.VISIBLE
        panel.translationX = dx; panel.translationY = dy; panel.scaleX = s; panel.scaleY = s; panel.alpha = 0f
        panel.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f).alpha(1f)
            .setDuration(MORPH_MS).setInterpolator(DecelerateInterpolator()).start()
        refreshBubble()
    }

    private fun resetPanel() { panel.translationX = 0f; panel.translationY = 0f; panel.scaleX = 1f; panel.scaleY = 1f; panel.alpha = 1f }

    /** Offsets that move the panel's centre onto the button's centre (both are children of the host, so layout coordinates are comparable). */
    private fun toBubbleDx() = (bubble.x + bubblePx / 2f) - (panel.left + panel.width / 2f)
    private fun toBubbleDy() = (bubble.y + bubblePx / 2f) - (panel.top + panel.height / 2f)
    private fun scaleToBubble() = (bubblePx.toFloat() / panel.width.coerceAtLeast(1)).coerceIn(0.12f, 1f)

    // ---------------- the circular button ----------------
    /** Updates the button from the cards and shows / hides it. Shown only while minimized and a card exists. */
    private fun refreshBubble() {
        if (!minimized || cards.isEmpty()) { hideBubble(); return }
        val active = cards.values.filter { !it.finished }
        if (active.isEmpty()) {   // the last cards are only showing their end state
            when (cards.values.last().status) {
                Status.OK -> bubble.update(RingView.Kind.OK, 1f, 0, "100%")
                Status.FAILED -> bubble.update(RingView.Kind.FAILED, 0f, 0, null)
                else -> bubble.update(RingView.Kind.CANCELLED, 0f, 0, null)
            }
            bubble.contentDescription = "Downloads finished"
        } else {
            val known = active.filter { it.total > 0L }
            if (known.isEmpty()) {
                bubble.update(RingView.Kind.BUSY, 0f, active.size, null)
            } else {
                val done = known.sumOf { it.done.coerceAtMost(it.total) }
                val total = known.sumOf { it.total }
                val f = (done.toFloat() / total).coerceIn(0f, 1f)
                bubble.update(RingView.Kind.RUNNING, f, active.size, "${(f * 100).toInt()}%")
            }
            bubble.contentDescription = "Downloads in progress: ${active.size} active"
        }
        showBubble()
    }

    private fun showBubble() {
        if (bubbleShown) return
        bubbleShown = true
        ensureBubblePlaced()
        bubble.animate().cancel()
        bubble.visibility = View.VISIBLE
        bubble.scaleX = 0.3f; bubble.scaleY = 0.3f; bubble.alpha = 0f
        bubble.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(MORPH_MS).setInterpolator(DecelerateInterpolator()).start()
    }

    private fun hideBubble() {
        if (!bubbleShown) return
        bubbleShown = false
        bubble.animate().cancel()
        bubble.animate().scaleX(0.3f).scaleY(0.3f).alpha(0f).setDuration(MORPH_MS).setInterpolator(AccelerateInterpolator())
            .withEndAction { if (!bubbleShown) bubble.visibility = View.GONE }.start()
    }

    /** First appearance: bottom-right corner, above the bottom edge. The position the user dragged to is kept afterwards. */
    private fun ensureBubblePlaced() {
        if (bubblePlaced) return
        if (host.width == 0 || host.height == 0) { host.post { ensureBubblePlaced() }; return }
        bubblePlaced = true
        bubble.x = (host.width - bubblePx - px(EDGE_DP)).toFloat()
        bubble.y = (host.height - bubblePx - px(EDGE_DP)).toFloat()
    }

    private fun keepBubbleOnScreen() { if (bubblePlaced) { bubble.x = clampX(bubble.x); bubble.y = clampY(bubble.y) } }
    private fun clampX(x: Float) = x.coerceIn(0f, (host.width - bubblePx).coerceAtLeast(0).toFloat())
    private fun clampY(y: Float) = y.coerceIn(0f, (host.height - bubblePx).coerceAtLeast(0).toFloat())

    /** Tap = expand. Drag (moved beyond touch slop) = move freely inside the screen, then settle at the nearest side edge. */
    private fun onBubbleTouch(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragDownX = e.rawX; dragDownY = e.rawY; dragStartX = v.x; dragStartY = v.y; dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && hypot(e.rawX - dragDownX, e.rawY - dragDownY) > touchSlop) dragging = true   // a small wobble still counts as a tap
                if (dragging) { v.x = clampX(dragStartX + e.rawX - dragDownX); v.y = clampY(dragStartY + e.rawY - dragDownY) }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) snapToEdge(v) else expand()
                dragging = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging) snapToEdge(v)
                dragging = false
                return true
            }
        }
        return false
    }

    private fun snapToEdge(v: View) {
        val m = px(EDGE_DP).toFloat()
        val left = v.x + bubblePx / 2f < host.width / 2f
        val tx = if (left) m else (host.width - bubblePx - m)
        v.animate().x(clampX(tx)).setDuration(200).setInterpolator(DecelerateInterpolator()).start()
    }

    // ---------------- nested views ----------------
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

    /** The header's minimize button: a rounded square with a horizontal bar (drawn, no image asset). */
    private class MinimizeGlyph(ctx: Context) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = d; color = Color.parseColor(LINE) }
        private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * d; strokeCap = Paint.Cap.ROUND; color = Color.parseColor(TEXT) }
        private val r = RectF()
        init { contentDescription = "Minimize downloads"; isClickable = true }
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            r.set(d / 2f, d / 2f, w - d / 2f, h - d / 2f)
            c.drawRoundRect(r, 8f * d, 8f * d, frame)
            c.drawLine(w * 0.3f, h * 0.5f, w * 0.7f, h * 0.5f, bar)
        }
    }

    /** The minimized indicator: a dark disc, a ring filled to the real percentage (spinning while the size is unknown), a download / check / cross glyph,
     *  a % badge and a count when several downloads run. */
    private class RingView(ctx: Context) : View(ctx) {
        enum class Kind { RUNNING, BUSY, OK, FAILED, CANCELLED }
        private val density = ctx.resources.displayMetrics.density
        private val stroke = 3f * density
        private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.parseColor(BG) }
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; color = Color.parseColor(LINE) }
        private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; strokeCap = Paint.Cap.ROUND; color = Color.parseColor(TEXT) }
        private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * density; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = Color.parseColor(TEXT) }
        private val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.parseColor(BG) }
        private val badgeEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = density; color = Color.parseColor(LINE) }
        private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; color = Color.parseColor(TEXT) }
        private val countFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.parseColor(TEXT) }
        private val countText = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; color = Color.parseColor(BG) }
        private val oval = RectF(); private val pill = RectF(); private val path = Path()
        private var kind = Kind.RUNNING; private var shown = 0f; private var phase = 0f
        private var count = 0; private var percent: String? = null
        private var glide: ValueAnimator? = null; private var spin: ValueAnimator? = null

        /** [target] = fraction 0..1. Failed / cancelled keep the ring where the transfer stopped. */
        fun update(k: Kind, target: Float, active: Int, pct: String?) {
            kind = k; count = active; percent = pct
            if (k == Kind.BUSY) startSpin() else stopSpin()
            if (k != Kind.FAILED && k != Kind.CANCELLED) glideTo(target.coerceIn(0f, 1f))
            invalidate()
        }

        private fun glideTo(f: Float) {
            glide?.cancel()
            if (f == shown) return
            glide = ValueAnimator.ofFloat(shown, f).apply {
                duration = 350; interpolator = DecelerateInterpolator()
                addUpdateListener { shown = it.animatedValue as Float; invalidate() }; start()
            }
        }

        private fun startSpin() {
            if (spin != null) return
            spin = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1100; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
                addUpdateListener { phase = it.animatedValue as Float; invalidate() }; start()
            }
        }
        private fun stopSpin() { spin?.cancel(); spin = null }
        override fun onDetachedFromWindow() { glide?.cancel(); stopSpin(); super.onDetachedFromWindow() }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val cx = w / 2f; val cy = h / 2f
            val r = minOf(w, h) / 2f - stroke / 2f - density          // ring sits inside the view's bounds
            oval.set(cx - r, cy - r, cx + r, cy + r)
            c.drawCircle(cx, cy, r, disc)
            c.drawCircle(cx, cy, r, track)
            val tone = when (kind) { Kind.FAILED -> ERR; Kind.CANCELLED -> MUTED; else -> TEXT }
            arc.color = Color.parseColor(tone); glyph.color = Color.parseColor(tone)
            if (kind == Kind.BUSY) c.drawArc(oval, -90f + phase * 360f, 100f, false, arc)
            else if (shown > 0f) c.drawArc(oval, -90f, 360f * shown, false, arc)

            val u = r * 0.2f                                           // glyph unit
            path.reset()
            when (kind) {
                Kind.OK -> { path.moveTo(cx - 1.4f * u, cy + 0.1f * u); path.lineTo(cx - 0.3f * u, cy + 1.2f * u); path.lineTo(cx + 1.6f * u, cy - 1.1f * u) }
                Kind.FAILED, Kind.CANCELLED -> {
                    path.moveTo(cx - u, cy - u); path.lineTo(cx + u, cy + u); path.moveTo(cx + u, cy - u); path.lineTo(cx - u, cy + u)
                }
                else -> {
                    path.moveTo(cx, cy - 2.2f * u); path.lineTo(cx, cy + 1.2f * u)
                    path.moveTo(cx - 1.2f * u, cy - 0.1f * u); path.lineTo(cx, cy + 1.2f * u); path.lineTo(cx + 1.2f * u, cy - 0.1f * u)
                    path.moveTo(cx - 2f * u, cy + 2.6f * u); path.lineTo(cx + 2f * u, cy + 2.6f * u)
                }
            }
            c.drawPath(path, glyph)

            percent?.let { t ->                                        // % badge, bottom-right
                label.textSize = 10f * density
                val bh = 16f * density; val bw = label.measureText(t) + 10f * density
                pill.set(w - bw - density, h - bh - density, w - density, h - density)
                c.drawRoundRect(pill, bh / 2f, bh / 2f, badge); c.drawRoundRect(pill, bh / 2f, bh / 2f, badgeEdge)
                val fm = label.fontMetrics
                c.drawText(t, pill.centerX(), pill.centerY() - (fm.ascent + fm.descent) / 2f, label)
            }
            if (count > 1) {                                           // how many are running, top-right
                val rr = 8f * density
                val ccx = w - rr - density; val ccy = rr + density
                c.drawCircle(ccx, ccy, rr, countFill)
                countText.textSize = 10f * density
                val fm = countText.fontMetrics
                c.drawText(count.toString(), ccx, ccy - (fm.ascent + fm.descent) / 2f, countText)
            }
        }
    }

    /** One download: name, percentage, bar, size, state line and its button (Cancel while running, Dismiss once it ended). */
    private inner class Card(val key: String, nm: String) {
        var status = Status.RUNNING
        val finished: Boolean get() = status != Status.RUNNING
        var done = 0L; var total = -1L
        var hide: Runnable? = null
        private fun t(sp: Float, color: String, bold: Boolean = false) = TextView(act).apply {
            textSize = sp; setTextColor(Color.parseColor(color)); includeFontPadding = false
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }
        val name = t(14f, TEXT, true).apply { text = nm; maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }
        val pct = t(13f, TEXT, true).apply { gravity = Gravity.END; setPadding(px(12), 0, 0, 0) }
        val bar = BarView(act)
        val size = t(12f, MUTED)
        val state = t(12f, MUTED).apply { gravity = Gravity.END; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(px(12), 0, 0, 0) }
        val action: TextView = TextView(act).apply {
            text = "Cancel"; textSize = 12f; setTextColor(Color.parseColor(TEXT)); includeFontPadding = false
            gravity = Gravity.CENTER; setPadding(px(12), px(6), px(12), px(6))
            background = GradientDrawable().apply { setColor(Color.TRANSPARENT); cornerRadius = dp(14); setStroke(px(1).coerceAtLeast(1), Color.parseColor(MUTED)) }
            setOnClickListener { if (finished) remove(this@Card) else cancelTapped(this@Card) }
        }
        val view = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(16), px(14), px(16), px(14))
            background = GradientDrawable().apply { setColor(Color.parseColor(BG)); cornerRadius = dp(14); setStroke(px(1).coerceAtLeast(1), Color.parseColor(LINE)) }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8) }
            addView(LinearLayout(act).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(name, LinearLayout.LayoutParams(0, -2, 1f)); addView(pct, LinearLayout.LayoutParams(-2, -2))
            }, LinearLayout.LayoutParams(-1, -2))
            addView(bar, LinearLayout.LayoutParams(-1, px(4)).apply { topMargin = px(10); bottomMargin = px(8) })
            addView(LinearLayout(act).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(size, LinearLayout.LayoutParams(-2, -2)); addView(state, LinearLayout.LayoutParams(0, -2, 1f))
                addView(action, LinearLayout.LayoutParams(-2, -2).apply { marginStart = px(8) })
            }, LinearLayout.LayoutParams(-1, -2))
            setOnClickListener {   // tapping an ended card: open Downloads for a success, then dismiss it
                if (!finished) return@setOnClickListener
                if (status == Status.OK) try { act.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {}
                remove(this@Card)
            }
        }
    }
}
