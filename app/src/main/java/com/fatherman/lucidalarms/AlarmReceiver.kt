package com.fatherman.lucidalarms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

// Android wakes the app here at alarm time, even with the screen off.
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val now = System.currentTimeMillis()
        val due = Store.takeDue(context, now)
        if (due.isEmpty()) return
        // if more than one is due at once, ring the latest; the older ones are skipped
        val pick = due.maxByOrNull { it.getLong("at") }!!
        due.filter { it !== pick }.forEach { Store.event(context, it.optString("id"), "skip", now, "late") }
        val kind = pick.optString("kind")
        // the phone moved a short time ago: wait until the pause after a move is over (same rule as the page)
        if (kind != "test") {
            val mv = NightService.moveMin(context, kind)
            val lm = maxOf(NightService.lastMove, Store.prefs(context).getLong("lastMove", 0L))
            if (mv > 0 && lm > 0 && now - lm < (mv * 60000).toLong()) {
                val na = lm + (mv * 60000).toLong()
                pick.put("at", na)
                Store.putBack(context, pick)
                Store.event(context, pick.optString("id"), "delay", now, na.toString())
                return
            }
        }
        // a DEILD alarm never interrupts a ringing WBTB alarm (same rule as the page)
        if (AlarmService.ringing && AlarmService.curKind == "wbtb" && kind == "deild") {
            Store.event(context, pick.optString("id"), "skip", now, "held")
            return
        }
        val svc = Intent(context, AlarmService::class.java).setAction(AlarmService.ACTION_RING)
            .putExtra("id", pick.optString("id"))
            .putExtra("kind", kind)
            .putExtra("fade", pick.optInt("fade", 0))
            .putExtra("loop", pick.optLong("loop", 0L))
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(svc) else context.startService(svc)
    }
}
