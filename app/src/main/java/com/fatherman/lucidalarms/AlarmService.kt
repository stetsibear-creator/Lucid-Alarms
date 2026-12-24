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
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.lang.ref.WeakReference
import org.json.JSONObject

// Plays the alarm in the foreground so the phone cannot pause it.
// DEILD: plays the song file once (rise, hold and fade-out are already in the file).
// WBTB: plays the song file and keeps repeating it (after the rise) until "Turn off alarm".
// Test: the phone's default alarm sound with a fade-in.
// Alarm volume goes to max while ringing, then the old volume comes back.
class AlarmService : Service() {
    companion object {
        const val ACTION_RING = "com.fatherman.lucidalarms.RING"
        const val ACTION_STOP = "com.fatherman.lucidalarms.STOP"
        const val ACTION_MUTE = "com.fatherman.lucidalarms.MUTE"
        const val CH = "ring_alarm"
        const val NID = 7
        const val WBTB_GIVEUP_MS = 12 * 60 * 1000L
        var ringScreen: WeakReference<RingActivity>? = null
        @Volatile var ringing = false
        @Volatile var curId: String? = null
        @Volatile var curKind: String = ""
        @Volatile var curRecall = false
        @Volatile var startedAt = 0L
        @Volatile var mutedUntil = 0L
        // how long this ring has played (quiet spells not counted) and how much of it was the slow rise
        @Volatile var playedMs = 0L
        @Volatile var rampMs = 0L
        @Volatile var riseSec = 0
        @Volatile var segStart = 0L
        @Volatile var segQuiet = false
        // [played ms, slow-rise ms] up to now
        fun ringStats(): LongArray {
            var pl = playedMs; var rp = rampMs
            if (ringing && !segQuiet && segStart > 0) {
                val d = (System.currentTimeMillis() - segStart).coerceAtLeast(0L)
                pl += d; rp += minOf(d, riseSec * 1000L)
            }
            return longArrayOf(pl, rp)
        }
    }

    private var player: MediaPlayer? = null
    private var wake: PowerManager.WakeLock? = null
    private val h = Handler(Looper.getMainLooper())
    private var started = 0L
    private var fadeMs = 0L
    private var loopMs = 0L
    private var muted = false
    private var night = 1f

    // the night screen's volume bar (1.0 = as set), same squared curve as the alarm %
    private var boost: LoudnessEnhancer? = null
    private fun nightK(): Float {
        if (curKind == "test") return 1f
        val a = try { JSONObject(Store.prefs(this).getString("nightPlan", "{}") ?: "{}").optDouble("alm", 1.0) } catch (e: Exception) { 1.0 }
        return if (a.isNaN()) 1f else a.toFloat().coerceIn(0.2f, 2f)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                if (!ringing) { stopSelf(); return START_NOT_STICKY }
                val how = intent.getStringExtra("how") ?: (if (curKind == "wbtb") "turnoff" else "stop")
                stopAll(how); return START_NOT_STICKY
            }
            ACTION_MUTE -> {
                if (!ringing) { stopSelf(); return START_NOT_STICKY }
                mute(intent.getLongExtra("ms", 0L)); return START_NOT_STICKY
            }
        }
        val id = intent?.getStringExtra("id") ?: "test"
        val kind = intent?.getStringExtra("kind") ?: "test"
        if (ringing) endCurrent("cut")
        curId = id; curKind = kind
        curRecall = intent?.getBooleanExtra("recall", false) ?: false
        goForeground()
        startRinging(intent?.getIntExtra("fade", 30) ?: 30, intent?.getLongExtra("loop", 0L) ?: 0L)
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
        val wbtb = curKind == "wbtb"
        // WBTB "Turn off alarm" opens the app so the awake screen shows; DEILD "Stop" just stops
        val act = if (wbtb) PendingIntent.getActivity(
            this, 5, Intent(this, MainActivity::class.java).putExtra("turnoff", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        ) else PendingIntent.getService(
            this, 4, Intent(this, AlarmService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = when (curKind) { "wbtb" -> if (curRecall) "Dream recall: write your dream" else "WBTB alarm: time to wake up"; "deild" -> "Dream alarm: stay still, go back to sleep"; else -> "Test alarm ringing" }
        val n = Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_fg)
            .setContentTitle("Lucid Alarms")
            .setContentText(text)
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setFullScreenIntent(full, true)
            .setContentIntent(full)
            .addAction(Notification.Action.Builder(null, if (wbtb) (if (curRecall) "I'm awake" else "I'm awake and ready") else "Stop", act).build())
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(NID, n)
    }

    private fun startRinging(fadeSec: Int, loop: Long) {
        ringing = true; muted = false
        playedMs = 0L; rampMs = 0L; riseSec = fadeSec; segStart = System.currentTimeMillis(); segQuiet = false
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        try { if (wake?.isHeld == true) wake?.release() } catch (e: Exception) { }
        val wbtb = curKind == "wbtb"
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lucid:ring").apply { acquire(if (wbtb) 3 * 60 * 60 * 1000L else 11 * 60 * 1000L) }
        // volume override: remember the old alarm volume, then go to max
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val p = Store.prefs(this)
        try {
            if (p.getInt("savedVol", -1) < 0) p.edit().putInt("savedVol", am.getStreamVolume(AudioManager.STREAM_ALARM)).apply()
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (e: Exception) { }
        loopMs = loop
        val f = curId?.let { Store.fileOf(this, it) }
        val useFile = curKind != "test" && f != null && f.exists() && f.length() > 44
        // the song file already has its rise baked in; only the default sound gets a fade here
        fadeMs = if (useFile) 0L else fadeSec.coerceIn(0, 300) * 1000L
        Store.event(this, curId, "ring", System.currentTimeMillis(), if (useFile) "song" else "default")
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(if (useFile) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                if (useFile) setDataSource(f!!.absolutePath)
                else {
                    val uri = RingtoneManager.getActualDefaultRingtoneUri(this@AlarmService, RingtoneManager.TYPE_ALARM)
                        ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                        ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                    setDataSource(this@AlarmService, uri)
                }
                // DEILD plays once; WBTB repeats from just after its rise; the default sound loops
                isLooping = !useFile
                if (useFile) setOnCompletionListener { mp ->
                    if (curKind == "wbtb") {
                        if (!muted) try { mp.seekTo(loopMs.toInt()); mp.start() } catch (e: Exception) { }
                    } else stopAll("done")
                }
                prepare()
                val v0 = if (fadeMs > 0) 0.02f else 1f
                val k = nightK()
                night = minOf(1f, k * k)
                // above "as set": the player cannot pass 100%, so add gain (in millibels)
                if (k > 1f) try {
                    boost = LoudnessEnhancer(audioSessionId).apply { setTargetGain((2000 * kotlin.math.log10(k * k)).toInt()); enabled = true }
                } catch (e: Exception) { }
                setVolume(v0 * night, v0 * night)
                start()
            }
        } catch (e: Exception) { }
        started = System.currentTimeMillis(); startedAt = started; mutedUntil = 0L
        h.post(fadeStep)
        // DEILD and test never ring longer than 10 min; WBTB rings until it is turned off,
        // or stops after 12 min without "I'm awake and ready" and counts as missed (the night goes on)
        if (!wbtb) h.postDelayed({ stopAll("done") }, 10 * 60 * 1000L)
        else { val s0 = startedAt; h.postDelayed({ if (ringing && curKind == "wbtb" && startedAt == s0) stopAll("unanswered") }, WBTB_GIVEUP_MS) }
    }

    private val fadeStep = object : Runnable {
        override fun run() {
            val pl = player ?: return
            if (fadeMs <= 0) return
            val t = System.currentTimeMillis() - started
            val x = (t.toFloat() / fadeMs).coerceIn(0f, 1f)
            val v = (0.02f + 0.98f * x * x).coerceIn(0f, 1f)
            try { pl.setVolume(v * night, v * night) } catch (e: Exception) { }
            if (x < 1f) h.postDelayed(this, 100)
        }
    }

    // the phone moved while WBTB rings: quiet for a while, then ring again from the start (rise included)
    private fun mute(ms: Long) {
        val pl = player ?: return
        if (ms <= 0) return
        muted = true
        if (!segQuiet) { val d = (System.currentTimeMillis() - segStart).coerceAtLeast(0L); playedMs += d; rampMs += minOf(d, riseSec * 1000L); segQuiet = true }
        mutedUntil = System.currentTimeMillis() + ms
        Store.event(this, curId, "mute", System.currentTimeMillis(), mutedUntil.toString())
        h.removeCallbacks(unmute)
        try { pl.pause() } catch (e: Exception) { }
        h.postDelayed(unmute, ms)
    }

    private val unmute = Runnable {
        muted = false; mutedUntil = 0L; started = System.currentTimeMillis(); startedAt = started
        segStart = started; segQuiet = false
        try { player?.seekTo(0); player?.start() } catch (e: Exception) { }
    }

    private fun releasePlayer() {
        h.removeCallbacksAndMessages(null)
        try { player?.stop() } catch (e: Exception) { }
        try { player?.release() } catch (e: Exception) { }
        player = null
        try { boost?.release() } catch (e: Exception) { }
        boost = null
    }

    // a newer alarm took over: end this one, keep the service running
    private fun endCurrent(how: String) {
        releasePlayer()
        Store.event(this, curId, "end", System.currentTimeMillis(), how)
    }

    private fun stopAll(how: String) {
        if (!ringing) return
        releasePlayer()
        val t = System.currentTimeMillis()
        Store.event(this, curId, "end", t, how)
        try { NightService.alarmEnded(this, curKind, how, t) } catch (e: Exception) { }
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val p = Store.prefs(this)
        val sv = p.getInt("savedVol", -1)
        if (sv >= 0) {
            try { am.setStreamVolume(AudioManager.STREAM_ALARM, sv, 0) } catch (e: Exception) { }
            p.edit().putInt("savedVol", -1).apply()
        }
        try { if (wake?.isHeld == true) wake?.release() } catch (e: Exception) { }
        ringing = false
        curId = null; curKind = ""
        ringScreen?.get()?.finish()
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        if (ringing) stopAll("stop")
        super.onDestroy()
    }
}
