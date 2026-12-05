package com.fatherman.lucidalarms

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences

object Store {
    fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("lucid", Context.MODE_PRIVATE)

    private fun opIntent(c: Context): PendingIntent = PendingIntent.getBroadcast(
        c, 1, Intent(c, AlarmReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    // setAlarmClock = a real alarm: exact, rings in Doze, shows the alarm icon in the status bar
    fun schedule(c: Context, at: Long, fadeSec: Int): String {
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (android.os.Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) return "need-exact"
        val show = PendingIntent.getActivity(
            c, 2, Intent(c, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return try {
            am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), opIntent(c))
            prefs(c).edit().putLong("nextAt", at).putInt("fade", fadeSec).apply()
            "ok"
        } catch (e: SecurityException) {
            "need-exact"
        }
    }

    fun cancel(c: Context) {
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(opIntent(c))
        prefs(c).edit().putLong("nextAt", 0L).apply()
    }
}
