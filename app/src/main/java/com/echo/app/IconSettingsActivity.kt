package com.echo.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Hidden APP ICON SETTINGS page (opened by the pull-to-refresh hold gesture in MainActivity).
 *
 * Launcher icon switching = Android activity-alias: every icon is an alias of MainActivity with its own icon and a LAUNCHER
 * filter; exactly one alias is enabled at a time (see AndroidManifest). A photo from the gallery cannot be a launcher-icon
 * resource (those are compiled into the APK), so it is processed on-device only and added as a pinned home-screen shortcut.
 */
class IconSettingsActivity : Activity() {
    private class Opt(val label: String, val alias: String, val fg: Int, val bg: String)

    private val opts = listOf(
        Opt("Default", "IconDefault", R.drawable.ic_fg, "#000000"),
        Opt("Teal", "IconTeal", R.mipmap.ic_alt_teal_fg, "#000000"),
        Opt("Teal Orbit", "IconTealOrbit", R.mipmap.ic_alt_orbit_fg, "#000000"),
        Opt("Gold", "IconGold", R.mipmap.ic_alt_gold_fg, "#000000"),
        Opt("Sky", "IconSky", R.mipmap.ic_alt_sky_fg, "#E6F4FB"),
        Opt("Mist", "IconMist", R.mipmap.ic_alt_mist_fg, "#F2F4F6"),
        Opt("v3", "IconV3", R.mipmap.ic_alt_v3_fg, "#000000")
    )
    private val shortcutId = "echo_custom_icon"
    private val pickCode = 7
    private var mode = 0                 // 0 = icon list, 1 = crop, 2 = preview
    private var source: Bitmap? = null   // decoded gallery image (memory only)
    private var cropped: Bitmap? = null  // 512 px square result of the crop

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun box(c: String, r: Int = 14) = GradientDrawable().apply { setColor(Color.parseColor(c)); cornerRadius = dp(r).toFloat() }
    private fun toast(m: String) { Toast.makeText(this, m, Toast.LENGTH_LONG).show() }
    private fun tv(t: String, sp: Float, c: String, bold: Boolean = false, g: Int = Gravity.START) = TextView(this).apply {
        text = t; textSize = sp; setTextColor(Color.parseColor(c)); gravity = g
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }
    private fun btn(t: String, bg: String, fg: String) = Button(this).apply {
        text = t; isAllCaps = false; setTextColor(Color.parseColor(fg)); background = box(bg)
        layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { setMargins(dp(4), 0, dp(4), 0) }
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        showMain()
    }

    override fun onBackPressed() {
        if (mode != 0) { source = null; cropped = null; showMain() } else super.onBackPressed()
    }

    // ---------------- launcher aliases ----------------
    private fun cn(o: Opt) = ComponentName(this, "com.echo.app.${o.alias}")

    private fun activeOpt(): Opt {
        for (o in opts) {
            val st = packageManager.getComponentEnabledSetting(cn(o))
            if (st == PackageManager.COMPONENT_ENABLED_STATE_ENABLED || (st == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && o === opts[0])) return o
        }
        return opts[0]
    }

    /** Enable the chosen alias first, then disable the others: there is never a moment without a launcher entry, and only one is visible after. */
    private fun setAlias(target: Opt) {
        val pm = packageManager
        pm.setComponentEnabledSetting(cn(target), PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        for (o in opts) if (o !== target) pm.setComponentEnabledSetting(cn(o), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
    }

    private fun choose(o: Opt) {
        if (o === activeOpt()) { toast("${o.label} icon is already active."); return }
        try {
            setAlias(o)
            toast("Icon changed to ${o.label}. Your launcher may take a few seconds to update.")
        } catch (e: Exception) { toast("The icon could not be changed on this device.") }
        showMain()
    }

    // ---------------- custom (gallery) icon ----------------
    private fun customFile() = File(filesDir, "custom_icon.png")

    private fun customPreview(): Bitmap? = try {
        val f = customFile()
        if (!f.exists()) null else BitmapFactory.decodeFile(f.absolutePath)?.let { Bitmap.createBitmap(it, 72, 72, 288, 288) }   // the 72 dp launcher window of the 108 dp canvas
    } catch (e: Exception) { null }

    /** 432 px adaptive-icon canvas (108 dp @ 4x). The crop fills the visible 72 dp window exactly; a zoomed copy sits behind it for the outer ring. */
    private fun makeAdaptive(crop: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(432, 432, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val p = Paint(Paint.FILTER_BITMAP_FLAG)
        c.drawBitmap(crop, null, Rect(0, 0, 432, 432), p)
        c.drawBitmap(crop, null, Rect(72, 72, 360, 360), p)
        return out
    }

    private fun applyCustom(crop: Bitmap) {
        try {
            val adaptive = makeAdaptive(crop)
            customFile().outputStream().use { adaptive.compress(Bitmap.CompressFormat.PNG, 100, it) }   // stays on this device, never uploaded
            val sm = getSystemService(ShortcutManager::class.java)
            val info = ShortcutInfo.Builder(this, shortcutId)
                .setShortLabel("ECHO").setLongLabel("ECHO")
                .setIcon(Icon.createWithAdaptiveBitmap(adaptive))
                .setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN))
                .build()
            val pinned = sm.pinnedShortcuts.any { it.id == shortcutId }
            if (pinned) {
                try { sm.enableShortcuts(listOf(shortcutId)) } catch (e: Exception) {}
                sm.updateShortcuts(listOf(info))
                toast("Your custom icon was updated on the home screen.")
            } else if (sm.isRequestPinShortcutSupported) {
                sm.requestPinShortcut(info, null)   // the launcher asks the user to confirm adding it
                toast("Confirm in the launcher dialog to add your custom icon.")
            } else {
                toast("Your launcher does not support adding home-screen shortcuts.")
            }
        } catch (e: Exception) { toast("The custom icon could not be applied.") }
        source = null; cropped = null
        showMain()
    }

    private fun restoreDefault() {
        try {
            setAlias(opts[0])
            customFile().delete()
            try {
                val sm = getSystemService(ShortcutManager::class.java)
                if (sm.pinnedShortcuts.any { it.id == shortcutId }) sm.disableShortcuts(listOf(shortcutId), "Custom icon removed. You can delete this shortcut.")
            } catch (e: Exception) {}
            toast("Default icon restored. Your launcher may take a few seconds to update.")
        } catch (e: Exception) { toast("The default icon could not be restored.") }
        showMain()
    }

    private fun pickPhoto() {
        try { startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), pickCode) }
        catch (e: ActivityNotFoundException) { toast("No gallery app was found.") }
    }

    override fun onActivityResult(r: Int, c: Int, d: Intent?) {
        super.onActivityResult(r, c, d)
        if (r != pickCode || c != RESULT_OK) return
        val uri = d?.data ?: return
        val bmp = loadBitmap(uri)
        if (bmp == null) toast("This image could not be opened.") else { source = bmp; showCrop(bmp) }
    }

    /** Decodes at most ~2048 px, honouring EXIF rotation. Reads the picked image only; nothing is sent anywhere. */
    private fun loadBitmap(uri: Uri): Bitmap? {
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
            val o = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) } ?: return null
            val orient = try {
                contentResolver.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) } ?: ExifInterface.ORIENTATION_NORMAL
            } catch (e: Exception) { ExifInterface.ORIENTATION_NORMAL }
            val deg = when (orient) { ExifInterface.ORIENTATION_ROTATE_90 -> 90f; ExifInterface.ORIENTATION_ROTATE_180 -> 180f; ExifInterface.ORIENTATION_ROTATE_270 -> 270f; else -> 0f }
            if (deg == 0f) return bmp
            return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg) }, true)
        } catch (e: Exception) { return null }
        catch (e: OutOfMemoryError) { return null }
    }

    // ---------------- screens ----------------
    /** Rounded preview of what the launcher shows: the centre 72 dp of a 108 dp adaptive icon (bleed = true), or an already cropped image. */
    private fun previewBox(sizeDp: Int, bg: String, d: Drawable, bleed: Boolean): FrameLayout {
        val f = FrameLayout(this).apply {
            background = box(bg, (sizeDp * 0.22f).toInt()); clipToOutline = true
            layoutParams = FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp), Gravity.CENTER)
        }
        val iv = ImageView(this).apply { setImageDrawable(d); scaleType = ImageView.ScaleType.FIT_XY }
        if (bleed) {
            val big = dp(sizeDp) * 3 / 2
            f.addView(iv, FrameLayout.LayoutParams(big, big).apply { leftMargin = -(big - dp(sizeDp)) / 2; topMargin = -(big - dp(sizeDp)) / 2 })
        } else f.addView(iv, FrameLayout.LayoutParams(-1, -1))
        return f
    }

    private fun cell(o: Opt, active: Boolean): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        val ring = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT); cornerRadius = dp(22).toFloat()
                setStroke(dp(2), Color.parseColor(if (active) "#F2F2F2" else "#1F1F1F"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(88), dp(88))
            addView(previewBox(72, o.bg, resources.getDrawable(o.fg, theme), true))
        }
        addView(ring)
        addView(tv(o.label, 12f, if (active) "#F2F2F2" else "#888888", active, Gravity.CENTER).apply { setPadding(0, dp(8), 0, 0) })
        addView(tv(if (active) "ACTIVE" else " ", 10f, "#6CB6FF", false, Gravity.CENTER).apply { letterSpacing = 0.15f })
        setOnClickListener { choose(o) }
    }

    private fun showMain() {
        mode = 0
        val active = activeOpt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(40), dp(24), dp(32)) }
        col.addView(tv("APP ICON SETTINGS", 13f, "#F2F2F2", true).apply { letterSpacing = 0.25f })
        col.addView(tv("Choose how ECHO appears on your launcher.", 13f, "#888888").apply { setPadding(0, dp(8), 0, dp(12)) })
        opts.chunked(3).forEach { chunk ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(16), 0, 0) }
            chunk.forEach { row.addView(cell(it, it === active)) }
            col.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        col.addView(tv("YOUR PHOTO", 13f, "#F2F2F2", true).apply { letterSpacing = 0.25f; setPadding(0, dp(40), 0, dp(8)) })
        col.addView(tv("Pick a photo, crop it and preview it. It is processed and stored on this device only and never uploaded.", 13f, "#888888"))
        customPreview()?.let { bmp ->
            col.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(16), 0, 0)
                addView(previewBox(56, "#000000", BitmapDrawable(resources, bmp), false), LinearLayout.LayoutParams(dp(56), dp(56)))
                addView(tv("Custom icon saved on this device", 13f, "#CCCCCC").apply { setPadding(dp(16), 0, 0, 0) })
            })
        }
        col.addView(LinearLayout(this).apply {
            setPadding(0, dp(16), 0, 0)
            addView(btn("Choose photo", "#F2F2F2", "#0B0B0B").apply { setOnClickListener { pickPhoto() } })
            addView(btn("Restore default", "#1A1A1A", "#FFFFFF").apply { setOnClickListener { restoreDefault() } })
        }, LinearLayout.LayoutParams(-1, -2))
        col.addView(tv("Android only lets an app switch between icons that are built into it, so the six icons above change the real launcher icon. " +
            "A photo icon is added as a home-screen shortcut instead. Some launchers need a few seconds, or a home-screen refresh, to show a change.", 11f, "#666666").apply { setPadding(0, dp(24), 0, 0) })
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0B0B0B")); isFillViewport = true; addView(col) })
    }

    private fun showCrop(bmp: Bitmap) {
        mode = 1
        val crop = CropView(this, bmp)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0B0B0B")) }
        root.addView(crop, FrameLayout.LayoutParams(-1, -1))
        root.addView(tv("Drag and pinch to fit your icon", 13f, "#CCCCCC", false, Gravity.CENTER).apply { setPadding(dp(24), dp(40), dp(24), 0) },
            FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(LinearLayout(this).apply {
            setPadding(dp(20), 0, dp(20), dp(28))
            addView(btn("Cancel", "#1A1A1A", "#FFFFFF").apply { setOnClickListener { source = null; showMain() } })
            addView(btn("Next", "#F2F2F2", "#0B0B0B").apply { setOnClickListener { val c = crop.result(512); cropped = c; showPreview(c) } })
        }, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
    }

    private fun showPreview(crop: Bitmap) {
        mode = 2
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(24), dp(40), dp(24), dp(32)) }
        col.addView(tv("PREVIEW", 13f, "#F2F2F2", true, Gravity.CENTER).apply { letterSpacing = 0.25f; setPadding(0, 0, 0, dp(32)) })
        col.addView(previewBox(160, "#000000", BitmapDrawable(resources, crop), false), LinearLayout.LayoutParams(dp(160), dp(160)))
        col.addView(previewBox(56, "#000000", BitmapDrawable(resources, crop), false), LinearLayout.LayoutParams(dp(56), dp(56)).apply { topMargin = dp(24) })
        col.addView(tv("Apply adds this icon to your home screen as an ECHO shortcut.", 13f, "#888888", false, Gravity.CENTER).apply { setPadding(0, dp(24), 0, dp(24)) })
        col.addView(LinearLayout(this).apply {
            addView(btn("Back", "#1A1A1A", "#FFFFFF").apply { setOnClickListener { source?.let { showCrop(it) } ?: showMain() } })
            addView(btn("Apply", "#F2F2F2", "#0B0B0B").apply { setOnClickListener { applyCustom(crop) } })
        }, LinearLayout.LayoutParams(-1, -2))
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0B0B0B")); isFillViewport = true; addView(col) })
    }

    /** Pan + pinch under a fixed square frame; result() returns the framed area as a size x size bitmap. */
    private class CropView(c: Context, private val bmp: Bitmap) : View(c) {
        private val m = Matrix()
        private val vals = FloatArray(9)
        private val frame = RectF()
        private var minScale = 1f
        private var lx = 0f
        private var ly = 0f
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dim = Paint().apply { color = 0xB3000000.toInt() }
        private val line = Paint().apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 3f; isAntiAlias = true }
        private val scaler = ScaleGestureDetector(c, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean { zoom(d.scaleFactor, d.focusX, d.focusY); return true }
        })

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            val s = min(w, h) * 0.82f
            frame.set((w - s) / 2f, (h - s) / 2f, (w + s) / 2f, (h + s) / 2f)
            minScale = max(s / bmp.width, s / bmp.height)
            m.reset()
            m.postScale(minScale, minScale)
            m.postTranslate(frame.centerX() - bmp.width * minScale / 2f, frame.centerY() - bmp.height * minScale / 2f)
        }

        private fun scaleNow(): Float { m.getValues(vals); return vals[Matrix.MSCALE_X] }

        private fun zoom(f: Float, px: Float, py: Float) {
            val cur = scaleNow()
            val t = (cur * f).coerceIn(minScale, minScale * 8f)
            m.postScale(t / cur, t / cur, px, py)
            clamp(); invalidate()
        }

        /** The image always covers the frame. */
        private fun clamp() {
            val r = RectF(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
            m.mapRect(r)
            var dx = 0f
            var dy = 0f
            if (r.left > frame.left) dx = frame.left - r.left else if (r.right < frame.right) dx = frame.right - r.right
            if (r.top > frame.top) dy = frame.top - r.top else if (r.bottom < frame.bottom) dy = frame.bottom - r.bottom
            m.postTranslate(dx, dy)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            scaler.onTouchEvent(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { lx = e.x; ly = e.y }
                MotionEvent.ACTION_MOVE -> if (e.pointerCount == 1 && !scaler.isInProgress) {
                    m.postTranslate(e.x - lx, e.y - ly); clamp(); invalidate(); lx = e.x; ly = e.y
                }
                MotionEvent.ACTION_POINTER_UP -> { val i = if (e.actionIndex == 0) 1 else 0; lx = e.getX(i); ly = e.getY(i) }
            }
            return true
        }

        override fun onDraw(c: Canvas) {
            c.drawBitmap(bmp, m, paint)
            val w = width.toFloat()
            val h = height.toFloat()
            c.drawRect(0f, 0f, w, frame.top, dim)
            c.drawRect(0f, frame.bottom, w, h, dim)
            c.drawRect(0f, frame.top, frame.left, frame.bottom, dim)
            c.drawRect(frame.right, frame.top, w, frame.bottom, dim)
            c.drawRect(frame, line)
        }

        fun result(size: Int): Bitmap {
            val inv = Matrix()
            m.invert(inv)
            val r = RectF(frame)
            inv.mapRect(r)
            val l = max(0, r.left.toInt())
            val t = max(0, r.top.toInt())
            val s = max(1, min(min(bmp.width - l, bmp.height - t), min(r.width(), r.height()).toInt()))
            return Bitmap.createScaledBitmap(Bitmap.createBitmap(bmp, l, t, s, s), size, size, true)
        }
    }
}
