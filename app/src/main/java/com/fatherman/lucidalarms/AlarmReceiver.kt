package com.fatherman.lucidalarms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

// Android wakes the app here at alarm time, even with the screen off.
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Store.prefs(context).edit().putLong("nextAt", 0L).apply()
        val svc = Intent(context, AlarmService::class.java).setAction(AlarmService.ACTION_RING)
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(svc) else context.startService(svc)
    }
}
