package com.echo.app

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/**
 * Phase 2 - the in-app "Update available" popup (native recreation of the ECHO website's Update App popup: THE OG look, sharp corners,
 * latest version on top, "What's new" from the server's changelog, one clear Download button).
 *
 * Shown only when UpdateCheck reports UpdateAvailable (server versionCode > installed). Equal / lower / unreachable => never shown.
 * Show rule: every fresh app-open check that finds a newer version may show the popup again until that version is installed.
 * Download / progress / checksum / install hand-off are done by [ApkUpdater.downloadUpdate]; this class is only UI + the show rules.
 */
class UpdatePopup(private val act: Activity, private val updater: ApkUpdater) {
    companion object {
        private const val PREFS = "echo"
        private const val PREF_CODE = "upd_code"   // legacy cooldown keys, cleared for older installs
        private const val PREF_AT = "upd_at"
        private const val PREF_MAND = "upd_mandatory_code"   // versionCode of the last mandatory update the server demanded; the gate stays up (even offline) until installed >= it

        /** Clear legacy cooldown values; retained for ApkUpdater compatibility. */
        fun clearCooldown(ctx: Context) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(PREF_CODE).remove(PREF_AT).apply()
        }

        // THE OG palette (same values the native ECHO screens use)
        private const val BG = "#0B0B0B"; private const val LINE = "#2B2B2B"; private const val FIELD = "#1A1A1A"
        private const val TEXT = "#F2F2F2"; private const val BODY = "#CCCCCC"; private const val MUTED = "#888888"; private const val ERR = "#FF6B6B"
    }

    private enum class S { IDLE, DOWNLOADING, VERIFYING, FAILED, HANDOFF }

    private var pending: UpdateCheck.Result.UpdateAvailable? = null
    private var started = false
    private var dialog: Dialog? = null
    private var info: UpdateCheck.Info? = null
    private var state = S.IDLE
    private var statusText: String? = null
    private var pendingMsg: String? = null   // gate without package data (offline / unverifiable): message to show
    private var gate = false                 // the dialog on screen is a MANDATORY gate
    /** MainActivity hides the WebView while the gate is up. */
    var onGate: ((Boolean) -> Unit)? = null
    val isBlocking: Boolean get() = gate && dialog?.isShowing == true

    init { updater.onInstallFailed = { m -> if (isBlocking && info != null) { state = S.FAILED; statusText = m; render() } } }

    private val prefs get() = act.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun mandPending() = prefs.getLong(PREF_MAND, 0L)
    private fun setMand(code: Long) { if (code > mandPending()) prefs.edit().putLong(PREF_MAND, code).apply() }
    private fun clearMand() { if (mandPending() != 0L) prefs.edit().remove(PREF_MAND).apply() }
    private fun closeDialog() { try { dialog?.dismiss() } catch (e: Exception) {}; dialog = null }

    private lateinit var bar: ProgressBar
    private lateinit var status: TextView
    private lateinit var later: Button
    private lateinit var go: Button

    private fun dp(n: Int) = (n * act.resources.displayMetrics.density).toInt()
    private fun c(h: String) = Color.parseColor(h)

    // ---------------- entry points (called by MainActivity) ----------------
    fun onResult(r: UpdateCheck.Result) {
        val installed = UpdateCheck.installedVersionCode(act)
        val working = state == S.DOWNLOADING || state == S.VERIFYING || state == S.HANDOFF
        when (r) {
            is UpdateCheck.Result.UpdateAvailable -> {
                if (r.info.mandatory) setMand(r.info.versionCode)
                else { clearMand(); if (isBlocking && (info == null || !working)) closeDialog() }   // the server no longer demands it: lift the gate
                pending = r
            }
            is UpdateCheck.Result.UpToDate -> { clearMand(); pending = null; pendingMsg = null; if (isBlocking) closeDialog() }
            is UpdateCheck.Result.MandatoryUnverified -> { if (installed != null) setMand(installed + 1); pending = null; gateMessage("This required update could not be verified (${r.reason}). Please try again later or contact the ECHO admin.") }
            is UpdateCheck.Result.Unavailable -> {
                pending = null
                if (installed != null && mandPending() > installed) gateMessage("A required ECHO update must be installed first. Connect to the internet and tap Retry.")
                else { clearMand(); pendingMsg = null }
            }
        }
        tryShow()
    }
    fun onStart() {
        started = true
        val installed = UpdateCheck.installedVersionCode(act)
        if (installed != null) {
            if (mandPending() > installed) {
                if (dialog?.isShowing != true && pending == null && pendingMsg == null) pendingMsg = "Checking for the required update…"   // gate goes up BEFORE the network answers
                if (isBlocking && state == S.HANDOFF) { state = S.IDLE; statusText = if (info != null) "The update is not installed yet. Tap Install update to continue." else null; render() }   // returned from Android's installer without finishing
            } else { clearMand(); if (isBlocking && (info?.versionCode ?: 0L) in 1..installed) closeDialog() }
        }
        tryShow()
    }
    fun onStop() { started = false }
    fun dismiss() { pending = null; pendingMsg = null; closeDialog() }

    private fun gateMessage(msg: String) {
        if (isBlocking && info == null) { state = S.FAILED; statusText = msg; render() }   // gate already up in message mode: update it
        else if (!isBlocking) pendingMsg = msg
    }

    private fun tryShow() {
        if (!started || act.isFinishing || act.isDestroyed) return
        val installed = UpdateCheck.installedVersionCode(act) ?: return   // never for an up-to-date app: re-read the installed versionCode right now
        val p = pending
        if (p != null) {
            if (p.info.versionCode <= installed) { pending = null; return }
            val upgrade = isBlocking && info == null && p.info.mandatory   // message-only gate -> full gate with the download
            if (dialog?.isShowing == true && !upgrade) return
            if (upgrade) closeDialog()
            pending = null; pendingMsg = null
            // No reminder cooldown: if the server still reports a newer version, show it on every app-open check.
            try { show(p.info, null) } catch (e: Exception) { dialog = null; setGate(false) }   // a UI problem must never affect the app
            return
        }
        val m = pendingMsg ?: return
        if (dialog?.isShowing == true) return
        pendingMsg = null
        if (mandPending() <= installed) return
        try { show(null, m) } catch (e: Exception) { dialog = null; setGate(false) }
    }
    private fun setGate(on: Boolean) { gate = on; try { onGate?.invoke(on) } catch (e: Exception) {} }

    // ---------------- UI ----------------
    private fun label(t: String) = TextView(act).apply {
        text = t.uppercase(Locale.ROOT); textSize = 11f; setTextColor(c(MUTED)); letterSpacing = 0.14f; setTypeface(typeface, Typeface.BOLD)
    }
    private fun button(primary: Boolean) = Button(act).apply {
        isAllCaps = false; textSize = 15f; setTypeface(typeface, Typeface.BOLD); stateListAnimator = null; minimumHeight = 0; minHeight = 0
        setTextColor(c(if (primary) BG else TEXT))
        background = GradientDrawable().apply { setColor(c(if (primary) TEXT else FIELD)); cornerRadius = 0f }   // sharp
    }
    private fun sizeText(b: Long) = String.format(Locale.US, "%.1f MB", b / 1048576.0)

    private inner class CappedScroll(private val maxPx: Int) : ScrollView(act) {
        override fun onMeasure(w: Int, h: Int) { super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxPx, View.MeasureSpec.AT_MOST)) }
    }

    private fun show(i: UpdateCheck.Info?, msg: String?) {
        val mandatory = i == null || i.mandatory   // message-only gate is always mandatory
        info = i; state = if (msg != null) S.FAILED else S.IDLE; statusText = msg; setGate(mandatory)
        val installedName = try { act.packageManager.getPackageInfo(act.packageName, 0).versionName } catch (e: Exception) { null }

        val card = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(c(BG)); setStroke(dp(1), c(LINE)); cornerRadius = 0f }
            setPadding(dp(22), dp(22), dp(22), dp(18))
        }
        card.addView(label(if (mandatory) "Required update" else "Update available"))
        card.addView(TextView(act).apply {
            text = if (i != null) "ECHO ${i.versionName}" else "ECHO update required"; textSize = 28f; setTextColor(c(TEXT)); setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(8), 0, 0)
        })
        val meta = ArrayList<String>()
        if (!installedName.isNullOrBlank()) meta.add("You have $installedName")
        if (i != null && i.sizeBytes > 0) meta.add(sizeText(i.sizeBytes))
        if (meta.isNotEmpty()) card.addView(TextView(act).apply { text = meta.joinToString("  ·  "); textSize = 13f; setTextColor(c(MUTED)); setPadding(0, dp(4), 0, 0) })

        if (mandatory) card.addView(TextView(act).apply { text = "This update is required. ECHO can't be used until it is installed. Your account and settings are kept."; textSize = 14f; setTextColor(c(BODY)); setPadding(0, dp(12), 0, 0) })
        if (i != null && i.changelog.isNotEmpty()) {   // hidden when the server sent no description (same as the website)
            card.addView(View(act).apply { setBackgroundColor(c(LINE)) }, LinearLayout.LayoutParams(-1, dp(1)).apply { setMargins(0, dp(16), 0, dp(14)) })
            card.addView(label("What's new"))
            val list = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, 0) }
            i.changelog.forEach { line ->
                list.addView(TextView(act).apply { text = "•  $line"; textSize = 14f; setTextColor(c(BODY)); setLineSpacing(0f, 1.15f); setPadding(0, 0, 0, dp(6)) })
            }
            card.addView(CappedScroll((act.resources.displayMetrics.heightPixels * 0.34f).toInt()).apply { addView(list) }, LinearLayout.LayoutParams(-1, -2))
        }

        bar = ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; isIndeterminate = true; visibility = View.GONE
            indeterminateTintList = ColorStateList.valueOf(c(TEXT))
            val track = GradientDrawable().apply { setColor(c(FIELD)) }
            val fill = ClipDrawable(GradientDrawable().apply { setColor(c(TEXT)) }, Gravity.START, ClipDrawable.HORIZONTAL)
            progressDrawable = LayerDrawable(arrayOf(track, fill)).apply { setId(0, android.R.id.background); setId(1, android.R.id.progress) }
        }
        card.addView(bar, LinearLayout.LayoutParams(-1, dp(4)).apply { setMargins(0, dp(18), 0, 0) })
        status = TextView(act).apply { textSize = 13f; setTextColor(c(MUTED)); setPadding(0, dp(8), 0, 0); visibility = View.GONE }
        card.addView(status)

        later = button(false).apply { setOnClickListener { onLater() }; if (mandatory) visibility = View.GONE }   // no Later / Ignore / Cancel on a mandatory update
        go = button(true).apply { setOnClickListener { onGo() } }
        val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        if (!mandatory) row.addView(later, LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(0, 0, dp(6), 0) })
        row.addView(go, LinearLayout.LayoutParams(0, dp(48), 2f).apply { setMargins(if (mandatory) 0 else dp(6), 0, 0, 0) })
        card.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })

        val d = Dialog(act)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setContentView(card)
        d.setCanceledOnTouchOutside(false)   // never closes on an outside tap (optional and mandatory)
        if (mandatory) d.setCancelable(false)   // Back cannot dismiss the gate
        d.setOnDismissListener {
            if (dialog === d) {
                if (state == S.DOWNLOADING || state == S.VERIFYING) updater.cancelUpdate()   // closed while working (e.g. activity ending): stop the download
                dialog = null
                setGate(false)
            }
        }
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); setDimAmount(0.75f)
            setLayout(minOf((act.resources.displayMetrics.widthPixels * 0.88f).toInt(), dp(420)), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog = d
        render()
        d.show()
    }

    private fun render() {
        val d = dialog ?: return
        val busy = state == S.DOWNLOADING || state == S.VERIFYING
        d.setCancelable(!busy && !gate)   // optional: Back = "Later" while idle, ignored while downloading. Mandatory: Back never closes it
        bar.visibility = if (busy) View.VISIBLE else View.GONE
        if (state == S.VERIFYING) bar.isIndeterminate = true
        status.visibility = if (statusText.isNullOrEmpty()) View.GONE else View.VISIBLE
        status.text = statusText ?: ""
        status.setTextColor(c(if (state == S.FAILED) ERR else MUTED))
        later.text = if (state == S.DOWNLOADING) "Cancel" else "Later"
        later.isEnabled = state != S.VERIFYING; later.alpha = if (later.isEnabled) 1f else 0.4f
        val noPkg = info == null
        go.text = when (state) {
            S.IDLE -> if (noPkg) "Retry" else "Download update"; S.DOWNLOADING -> "Downloading…"; S.VERIFYING -> "Checking…"
            S.FAILED -> if (noPkg) "Retry" else "Try again"; S.HANDOFF -> if (gate) "Install update" else "Installing…"
        }
        go.isEnabled = !busy && (state != S.HANDOFF || gate); go.alpha = if (go.isEnabled) 1f else 0.5f   // mandatory: never a dead button after the hand-off
    }

    private fun onLater() {
        when (state) {
            S.DOWNLOADING -> { updater.cancelUpdate(); state = S.IDLE; statusText = "Download cancelled."; render() }
            S.IDLE, S.FAILED -> dialog?.dismiss()   // the 6-hour clock already started when the popup was shown
            else -> {}
        }
    }

    private fun onGo() {
        if (state != S.IDLE && state != S.FAILED && !(state == S.HANDOFF && gate)) return
        val i = info
        if (i == null) {   // message-only gate: ask the server again
            state = S.VERIFYING; statusText = "Checking for the required update…"; render()
            UpdateCheck.run(act) { onResult(it) }
            return
        }
        state = S.DOWNLOADING; statusText = null; bar.isIndeterminate = true; render()
        updater.downloadUpdate(i, object : ApkUpdater.UpdateListener {
            override fun onProgress(done: Long, total: Long) {
                if (state != S.DOWNLOADING) return
                if (total > 0) {
                    val pct = (done * 100 / total).toInt().coerceIn(0, 100)
                    bar.isIndeterminate = false; bar.progress = (done * 1000 / total).toInt().coerceIn(0, 1000)
                    statusText = "Downloading…  ${sizeText(done)} of ${sizeText(total)}  ·  $pct%"
                } else { bar.isIndeterminate = true; statusText = "Downloading…  ${sizeText(done)}" }
                render()
            }
            override fun onWaiting(reason: String) { if (state == S.DOWNLOADING) { bar.isIndeterminate = true; statusText = reason; render() } }
            override fun onVerifying() { state = S.VERIFYING; statusText = "Checking the update…"; render() }
            override fun onFailed(message: String) { state = S.FAILED; statusText = message; render() }
            override fun onHandoff() {
                state = S.HANDOFF
                if (gate) { statusText = "Finish the installation in Android's installer, then return to ECHO."; render() }   // the gate stays: ECHO is unlocked only when the new versionCode is installed
                else closeDialog()
            }
        })
    }
}
