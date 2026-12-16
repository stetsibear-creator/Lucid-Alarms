package com.fatherman.lucidalarms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

// After a phone restart (or an app update) Android forgets scheduled alarms: put them back.
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val a = intent.action ?: return
        if (a != Intent.ACTION_BOOT_COMPLETED && a != Intent.ACTION_LOCKED_BOOT_COMPLETED && a != Intent.ACTION_MY_PACKAGE_REPLACED && a != "android.intent.action.QUICKBOOT_POWERON") return
        val now = System.currentTimeMillis()
        try {
            // alarms more than 10 min past while the phone was off: logged as skipped, not rung late
            Store.dropPast(context, now - 10 * 60000L)
            Store.reschedule(context)
            DayCue.restore(context)
            // the night part (cues, shake sensing) comes back too if a night is still going
            if (Store.nightCount(context) > 0 || NightService.plan(context).length() > 0 && Store.prefs(context).getString("natSess", "[]") != "[]") {
                val i = Intent(context, NightService::class.java)
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
            }
        } catch (e: Exception) { NightService.err(context, "boot", e) }
    }
}
