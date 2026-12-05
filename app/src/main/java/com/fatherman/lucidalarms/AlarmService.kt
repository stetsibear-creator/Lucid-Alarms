package com.fatherman.lucidalarms

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.lang.ref.WeakReference

// Plays the alarm in the foreground so the phone cannot pause it, fades it in,
// turns alarm volume to max while ringing, then puts the old volume back.
class AlarmService : Service() {
    companion object {
        const val ACTION_RING = "com.fatherman.lucidalarms.RING"
        const val ACTION_STOP = "com.fatherman.lucidalarms.STOP"
        const val CH = "ring_alarm"
        const val NID = 7
        var ringScreen: WeakReference<RingActivity>? = null
        @Volatile var ringing = false
    }

    private var player: MediaPlayer? = null
    private var wake: PowerManager.WakeLock? = null
    private val h = Handler(Looper.getMainLooper())
    private var started = 0L
    private var fadeMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopAll(); return START_NOT_STICKY }
        goForeground()
        if (!ringing) startRinging()
        return START_NOT_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CH) == null) {
            val ch = NotificationChannel(CH, "Alarms", NotificationManager.IMPORTANCE_HIGH)
            ch.setSound(null, null)
            ch.description = "Shows the alarm when it rings"
            ch.setBypassDnd(true)
            ch.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            nm.createNotificationChannel(ch)
        }
        val full = PendingIntent.getActivity(
            this, 3, Intent(this, RingActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 4, Intent(this, AlarmService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_fg)
            .setContentTitle("Lucid Alarms")
            .setContentText("Alarm ringing")
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setFullScreenIntent(full, true)
            .setContentIntent(full)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(NID, n)
    }

    private fun startRinging() {
        ringing = true
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lucid:ring").apply { acquire(11 * 60 * 1000L) }
        // volume override: remember the old alarm volume, then go to max
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val p = Store.prefs(this)
        try {
            if (p.getInt("savedVol", -1) < 0) p.edit().putInt("savedVol", am.getStreamVolume(AudioManager.STREAM_ALARM)).apply()
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (e: Exception) { }
        fadeMs = p.getInt("fade", 30).coerceIn(0, 300) * 1000L
        val uri = RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@AlarmService, uri)
                isLooping = true
                prepare()
                val v0 = if (fadeMs > 0) 0.02f else 1f
                setVolume(v0, v0)
                start()
            }
        } catch (e: Exception) { }
        started = System.currentTimeMillis()
        h.post(fadeStep)
        h.postDelayed({ stopAll() }, 10 * 60 * 1000L) // never ring longer than 10 min
    }

    private val fadeStep = object : Runnable {
        override fun run() {
            val pl = player ?: return
            val t = System.currentTimeMillis() - started
            val x = if (fadeMs <= 0) 1f else (t.toFloat() / fadeMs).coerceIn(0f, 1f)
            val v = (0.02f + 0.98f * x * x).coerceIn(0f, 1f) // slow start, sounds even to the ear
            try { pl.setVolume(v, v) } catch (e: Exception) { }
            if (x < 1f) h.postDelayed(this, 100)
        }
    }

    private fun stopAll() {
        h.removeCallbacksAndMessages(null)
        try { player?.stop() } catch (e: Exception) { }
        try { player?.release() } catch (e: Exception) { }
        player = null
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val p = Store.prefs(this)
        val sv = p.getInt("savedVol", -1)
        if (sv >= 0) {
            try { am.setStreamVolume(AudioManager.STREAM_ALARM, sv, 0) } catch (e: Exception) { }
            p.edit().putInt("savedVol", -1).apply()
        }
        try { if (wake?.isHeld == true) wake?.release() } catch (e: Exception) { }
        ringing = false
        ringScreen?.get()?.finish()
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        if (ringing) stopAll()
        super.onDestroy()
    }
}
