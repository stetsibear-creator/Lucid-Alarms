package com.fatherman.lucidalarms

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

// The writing timer on Dream notes. Android starts this at the end time, so it rings with the app
// closed or the phone locked: the cue sound every 10 s until Stop (at most 10 minutes).
class TimerService : Service() {
    companion object {
        private const val STOP = "com.fatherman.lucidalarms.TIMER_STOP"
        private const val NID = 14
        private const val CH = "timer"

        private fun ring(c: Context): PendingIntent {
            val i = Intent(c, TimerService::class.java)
            val f = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(c, 14, i, f) else PendingIntent.getService(c, 14, i, f)
        }

        fun set(c: Context, at: Long) {
            val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val show = PendingIntent.getActivity(c, 15, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), ring(c))
        }

        fun cancel(c: Context) {
            (c.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(ring(c))
            c.stopService(Intent(c, TimerService::class.java))
        }
    }

    private val h = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var wake: PowerManager.WakeLock? = null
    private var until = 0L

    private val again = object : Runnable {
        override fun run() {
            if (System.currentTimeMillis() > until) { stopSelf(); return }
            play()
            h.postDelayed(this, 10000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { stopSelf(); return START_NOT_STICKY }
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
                val ch = NotificationChannel(CH, "Writing timer", NotificationManager.IMPORTANCE_HIGH)
                ch.setSound(null, null); ch.setShowBadge(false)
                nm.createNotificationChannel(ch)
            }
            val open = PendingIntent.getActivity(this, 15, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val stop = PendingIntent.getService(this, 16, Intent(this, TimerService::class.java).setAction(STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else @Suppress("DEPRECATION") Notification.Builder(this)
            val n = b.setSmallIcon(R.drawable.ic_fg)
                .setContentTitle("Writing time is up")
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(Notification.Action.Builder(null, "Stop", stop).build())
                .build()
            if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) else startForeground(NID, n)
        } catch (e: Exception) { NightService.err(this, "timer", e); stopSelf(); return START_NOT_STICKY }
        if (wake == null) wake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lucid:timer").apply { setReferenceCounted(false); acquire(11 * 60000L) }
        until = System.currentTimeMillis() + 10 * 60000L
        h.removeCallbacks(again); h.post(again)
        return START_NOT_STICKY
    }

    private fun play() {
        val f = Store.fileOf(this, "timer")
        if (!f.exists()) return
        try {
            player?.release()
            player = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                setDataSource(f.absolutePath); prepare(); SleepRecService.quiet(this.duration + 3000L)
                setOnCompletionListener { MediaVol.restore(this@TimerService) }
                MediaVol.max(this@TimerService)
                start()
            }
        } catch (e: Exception) { NightService.err(this, "timerSound", e) }
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        try { player?.release() } catch (e: Exception) { }
        player = null
        try { MediaVol.restore(this) } catch (e: Exception) { }
        try { if (wake?.isHeld == true) wake?.release() } catch (e: Exception) { }
        super.onDestroy()
    }
}
