package com.fatherman.lucidalarms

import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.webkit.JavascriptInterface
import org.json.JSONObject

// The web page calls these as window.LucidNative.*
class NativeBridge(private val act: Activity) {
    @JavascriptInterface
    fun status(): String {
        val am = act.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val nm = act.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val pm = act.getSystemService(Context.POWER_SERVICE) as PowerManager
        return JSONObject().apply {
            put("exact", Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms())
            put("notif", nm.areNotificationsEnabled())
            put("full", Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent())
            put("battery", pm.isIgnoringBatteryOptimizations(act.packageName))
            put("nextAt", Store.prefs(act).getLong("nextAt", 0L))
            put("ringing", AlarmService.ringing)
        }.toString()
    }

    @JavascriptInterface
    fun scheduleTest(minutes: Double, fadeSec: Int): String {
        askNotifications()
        val at = System.currentTimeMillis() + (minutes * 60000).toLong()
        return Store.schedule(act, at, fadeSec)
    }

    @JavascriptInterface
    fun cancelTest() { Store.cancel(act) }

    @JavascriptInterface
    fun openSetting(which: String) {
        act.runOnUiThread {
            val pkg = Uri.parse("package:" + act.packageName)
            val i = when (which) {
                "exact" -> if (Build.VERSION.SDK_INT >= 31) Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg) else null
                "notif" -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, act.packageName)
                "full" -> if (Build.VERSION.SDK_INT >= 34) Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkg) else null
                "battery" -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg)
                else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
            }
            try { if (i != null) act.startActivity(i) }
            catch (e: Exception) {
                try { act.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)) } catch (e2: Exception) { }
            }
        }
    }

    private fun askNotifications() {
        if (Build.VERSION.SDK_INT >= 33) act.runOnUiThread {
            try { act.requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 11) } catch (e: Exception) { }
        }
    }
}
