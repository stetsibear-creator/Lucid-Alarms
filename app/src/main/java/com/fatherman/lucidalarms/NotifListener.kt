package com.fatherman.lucidalarms

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

// Notification access: every notification from another app that can make a sound or buzz
// makes the sleep-sound recorder ignore the microphone for a few seconds.
// The same access lets the recorder see other apps' media players (music, video, podcasts).
class NotifListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        try {
            if (sbn == null || sbn.packageName == packageName) return
            val nt = sbn.notification
            // ongoing ones are skipped, except ringing alarms and calls
            val rings = nt.category == Notification.CATEGORY_ALARM || nt.category == Notification.CATEGORY_CALL || nt.fullScreenIntent != null
            if (nt.flags and Notification.FLAG_ONGOING_EVENT != 0 && !rings) return
            var loud = true
            try {
                val r = Ranking()
                if (currentRanking.getRanking(sbn.key, r)) loud = r.importance >= NotificationManager.IMPORTANCE_DEFAULT
            } catch (e: Exception) { }
            if (loud) SleepRecService.quiet(6000L)
        } catch (e: Exception) { }
    }

    companion object {
        fun comp(c: Context) = ComponentName(c, NotifListener::class.java)
        fun ok(c: Context): Boolean = try {
            val s = Settings.Secure.getString(c.contentResolver, "enabled_notification_listeners") ?: ""
            s.split(':').any { ComponentName.unflattenFromString(it)?.packageName == c.packageName }
        } catch (e: Exception) { false }
    }
}
