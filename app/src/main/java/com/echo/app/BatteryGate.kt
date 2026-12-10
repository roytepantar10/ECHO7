package com.echo.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * "Battery: Unrestricted" prompt. While ECHO is battery-optimised the phone may delay or drop push alerts, so each fresh launch shows a dialog
 * until the exemption is granted. It is skippable: "Not now" hides it until the app is started again. The button opens the system's own allow-prompt (works on every Android
 * brand); on a few devices that prompt is missing, so it falls back to the battery settings list and finally to this app's settings page.
 * Once granted, a one-time (skippable) hint opens the brand's auto-start page where the brand has one (Xiaomi, Oppo, Vivo, Huawei, Samsung...).
 */
object BatteryGate {
    private var dialog: AlertDialog? = null
    @Volatile private var skipped = false   // "Not now" lasts until the process restarts (next cold launch asks again)
    private const val PREFS = "echo_push"
    private const val KEY_AUTOSTART_ASKED = "autostart_asked"

    fun granted(c: Context): Boolean =
        Build.VERSION.SDK_INT < 23 || (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(c.packageName)

    /** Call from onStart: shows the prompt while not granted (and not skipped), closes it the moment it is granted. */
    fun check(a: Activity) {
        try {
            if (granted(a)) { dialog?.dismiss(); dialog = null; askAutoStartOnce(a); return }
            if (skipped || a.isFinishing || dialog?.isShowing == true) return
            dialog = AlertDialog.Builder(a)
                .setTitle("Allow background activity")
                .setMessage("To get ECHO alerts instantly, set Battery to \"Unrestricted\" for ECHO.\n\nTap Allow, then choose Allow / Unrestricted.")
                .setCancelable(false)
                .setPositiveButton("Allow", null)
                .setNegativeButton("Not now") { _, _ -> skipped = true }
                .create().also { d ->
                    d.setCanceledOnTouchOutside(false)
                    d.setOnShowListener { d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { openPrompt(a) } }   // own listener: the dialog stays open after the tap
                    d.show()
                }
        } catch (e: Exception) { /* never block the app because of this screen */ }
    }

    private fun openPrompt(a: Activity) {
        val pkg = Uri.parse("package:" + a.packageName)
        val tries = listOf(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
        )
        for (i in tries) { try { a.startActivity(i); return } catch (e: Exception) { } }
        dialog?.dismiss(); dialog = null   // no settings screen at all on this device: do not lock the user out
    }

    private fun autoStartIntents(): List<Intent> {
        fun c(p: String, cls: String) = Intent().setComponent(ComponentName(p, cls))
        return listOf(
            c("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            c("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            c("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
            c("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"),
            c("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            c("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            c("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            c("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
            c("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            c("com.transsion.phonemaster", "com.cloud.sdk.commonutil.activity.AutoStartActivity"),
            c("com.letv.android.letvsafe", "com.letv.android.letvsafe.AutobootManageActivity"),
            c("com.asus.mobilemanager", "com.asus.mobilemanager.powersaver.PowerSaverSettings")
        )
    }

    /** One-time hint after the battery exemption: brands with a separate auto-start list get a skippable shortcut to it. */
    private fun askAutoStartOnce(a: Activity) {
        val p = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getBoolean(KEY_AUTOSTART_ASKED, false)) return
        val pm = a.packageManager
        val target = autoStartIntents().firstOrNull { pm.resolveActivity(it, 0) != null } ?: return   // no known auto-start page on this brand: nothing to ask
        p.edit().putBoolean(KEY_AUTOSTART_ASKED, true).apply()
        AlertDialog.Builder(a)
            .setTitle("One more step")
            .setMessage("Your phone also has an auto-start / background list. Turn ECHO on there so alerts keep arriving after the app is closed.")
            .setPositiveButton("Open") { _, _ -> try { a.startActivity(target) } catch (e: Exception) { } }
            .setNegativeButton("Later", null)
            .show()
    }
}
