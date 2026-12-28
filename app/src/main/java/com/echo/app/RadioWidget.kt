package com.echo.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.widget.RemoteViews
import kotlin.math.*

/** Home screen Radio widget. It only mirrors the page-reported state held by EchoService; the page stays the only player. */
open class RadioWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) = sync(c)
    override fun onDisabled(c: Context) = sync(c)   // other styles may still be on the home screen

    companion object {
        private const val BARS = 24
        /** Every widget style; bars = 0 means no visualizer. */
        private class Style(val cls: Class<out RadioWidget>, val layout: Int, val bars: Int)
        private val styles = listOf(
            Style(RadioWidget::class.java, R.layout.widget_radio, 24),
            Style(RadioWidgetTop::class.java, R.layout.widget_radio_top, 24),
            Style(RadioWidgetSide::class.java, R.layout.widget_radio_side, 24),
            Style(RadioWidgetMini::class.java, R.layout.widget_radio_mini, 0),
            Style(RadioWidgetCat::class.java, R.layout.widget_radio_cat, 24))
        private val ui = Handler(Looper.getMainLooper())
        private val levels = FloatArray(BARS)
        @Volatile private var pageLevels: FloatArray? = null   // computed by the page from its OWN audio (no permission needed)
        @Volatile private var pageAt = 0L

        /** True when a widget can actually be seen: the page skips the work otherwise. */
        fun wantsLevels(c: Context) = running && c.getSystemService(PowerManager::class.java).isInteractive

        fun onPageLevels(csv: String) {
            val f = csv.split(',').mapNotNull { it.toIntOrNull() }
            if (f.size != BARS) return
            pageLevels = FloatArray(BARS) { (f[it] / 100f).coerceIn(0f, 1f) }
            pageAt = android.os.SystemClock.elapsedRealtime()
        }
        private var phase = 0f
        private var title: String? = null
        @Volatile private var running = false
        private var app: Context? = null

        /** True when any Radio widget style is already on a home screen. */
        fun added(c: Context) = styles.any { ids(c, it).isNotEmpty() }

        private fun ids(c: Context, s: Style) = AppWidgetManager.getInstance(c).getAppWidgetIds(ComponentName(c, s.cls))

        fun sync(context: Context, track: String? = EchoService.radioTrack) {
            val c = context.applicationContext
            app = c; title = track
            ui.post {
                val live = EchoService.instance != null && MainActivity.instance != null && EchoService.radioActive
                val playing = live && EchoService.radioState != "paused"
                val open = PendingIntent.getActivity(c, 20, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
                if (!playing) { stop(); levels.fill(0f) }
                var animate = false
                for (st in styles) {
                    val ids = ids(c, st)
                    if (ids.isEmpty()) continue
                    val v = RemoteViews(c.packageName, st.layout)
                    v.setTextViewText(R.id.w_title, title?.takeIf { it.isNotBlank() } ?: "ECHO Radio")
                    v.setTextViewText(R.id.w_label, when {
                        !live -> "ECHO · TAP TO OPEN"
                        EchoService.radioState == "buffering" -> "ECHO · BUFFERING"
                        playing -> "ECHO · ON AIR"
                        else -> "ECHO · PAUSED" })
                    v.setImageViewResource(R.id.w_play, if (playing) R.drawable.w_pause else R.drawable.w_play)
                    v.setOnClickPendingIntent(R.id.w_play, if (!live) open else PendingIntent.getService(c, if (playing) 22 else 21,
                        Intent(c, EchoService::class.java).setAction(if (playing) EchoService.ACTION_RADIO_PAUSE else EchoService.ACTION_RADIO_PLAY),
                        PendingIntent.FLAG_IMMUTABLE))
                    v.setOnClickPendingIntent(R.id.w_root, open)
                    v.setOnClickPendingIntent(R.id.w_viz, open)
                    if (st.bars > 0) {
                        animate = true
                        if (!playing) v.setImageViewBitmap(R.id.w_viz, draw(st.bars))
                    }
                    AppWidgetManager.getInstance(c).updateAppWidget(ids, v)
                }
                if (!animate) stop() else if (playing && !running) start(c)
            }
        }

        private fun start(c: Context) {
            running = true; pageLevels = null
            ui.post(tick)
        }

        private fun stop() {
            running = false; ui.removeCallbacks(tick)
        }

        private val tick = object : Runnable {
            override fun run() {
                val c = app ?: return
                if (!running) return
                if (!c.getSystemService(PowerManager::class.java).isInteractive) { ui.postDelayed(this, 1000); return }
                val shown = styles.filter { it.bars > 0 && ids(c, it).isNotEmpty() }
                if (shown.isEmpty()) { stop(); return }
                read()
                for (st in shown) {
                    val v = RemoteViews(c.packageName, st.layout)
                    v.setImageViewBitmap(R.id.w_viz, draw(st.bars))
                    AppWidgetManager.getInstance(c).partiallyUpdateAppWidget(ids(c, st), v)
                }
                ui.postDelayed(this, 100)
            }
        }

        private fun read() {
            phase += 0.45f
            val real = pageLevels?.takeIf { android.os.SystemClock.elapsedRealtime() - pageAt < 1500 }
            for (i in 0 until BARS) levels[i] = when {
                EchoService.muted -> 0f
                real != null -> max(real[i], levels[i] * 0.7f)
                else -> 0.35f + 0.25f * sin(phase + i * 0.7f) * sin(phase * 0.37f + i * 0.23f)   // no readable audio (e.g. YouTube): soft animation
            }
        }

        private fun draw(n: Int): Bitmap {
            val bmp = Bitmap.createBitmap(n * 20, 80, Bitmap.Config.ARGB_8888)
            val cv = Canvas(bmp)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            for (i in 0 until n) {
                val level = levels[i * BARS / n]
                p.color = if (level > 0.05f) 0xFFFFB4A2.toInt() else 0x55FFFFFF
                val h = max(8f, level * 80f)
                cv.drawRoundRect(i * 20f + 5f, 40f - h / 2, i * 20f + 15f, 40f + h / 2, 5f, 5f, p)
            }
            return bmp
        }
    }
}

class RadioWidgetTop : RadioWidget()
class RadioWidgetSide : RadioWidget()
class RadioWidgetMini : RadioWidget()
class RadioWidgetCat : RadioWidget()
