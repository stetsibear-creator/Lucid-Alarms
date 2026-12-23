package com.fatherman.lucidalarms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

// Android wakes the app here at alarm time, even with the screen off.
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val now = System.currentTimeMillis()
        SleepRecService.quiet(5000)
        val due = Store.takeDue(context, now)
        if (due.isEmpty()) return
        // if more than one is due at once, ring the latest; the older ones are skipped
        val pick = due.maxByOrNull { it.getLong("at") }!!
        due.filter { it !== pick }.forEach { Store.event(context, it.optString("id"), "skip", now, "late") }
        val kind = pick.optString("kind")
        // silent after a shake: this alarm is skipped completely
        val beep = kind != "test" && Beep.on(context)
        if (kind != "test" && now < Store.prefs(context).getLong("silUntil", 0L)) {
            if (beep) Beep.play()
            Store.event(context, pick.optString("id"), "skip", now, "shake")
            return
        }
        // I'm up after the WBTB alarm: DEILD alarms wait (the app moves them later when I go back to sleep)
        if (kind == "deild" && Store.prefs(context).getBoolean("nAwake", false) && now - Store.prefs(context).getLong("nAwakeAt", 0L) < (if (Store.prefs(context).getBoolean("nRecall", false)) 15 * 60000L else 2 * 3600000L)) {
            pick.put("at", now + 5 * 60000L)
            Store.putBack(context, pick)
            return
        }
        // a DEILD alarm never interrupts a ringing WBTB alarm (same rule as the page)
        if (AlarmService.ringing && AlarmService.curKind == "wbtb" && kind == "deild") {
            Store.event(context, pick.optString("id"), "skip", now, "held")
            return
        }
        if (beep) Beep.play()
        val svc = Intent(context, AlarmService::class.java).setAction(AlarmService.ACTION_RING)
            .putExtra("id", pick.optString("id"))
            .putExtra("kind", kind)
            .putExtra("recall", pick.optBoolean("recall"))
            .putExtra("fade", pick.optInt("fade", 0))
            .putExtra("loop", pick.optLong("loop", 0L))
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(svc) else context.startService(svc)
    }
}
