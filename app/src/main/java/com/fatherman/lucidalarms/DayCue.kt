package com.fatherman.lucidalarms

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import org.json.JSONObject
import java.util.Calendar

// Daytime reality check cues: one exact alarm at a time. When it fires, the next one is set first,
// then the cue plays (unless it is a quiet time, outside the active hours, a night is running, or an alarm is ringing).
object DayCue {
    private fun pi(c: Context): PendingIntent = PendingIntent.getBroadcast(
        c, 7, Intent(c, DayCueReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    fun cfg(c: Context): JSONObject = try { JSONObject(Store.prefs(c).getString("dayCfg", "{}") ?: "{}") } catch (e: Exception) { JSONObject() }

    // a night (Start until the sleep session ends) pauses daytime cues; a stuck flag expires after 14 hours
    fun held(c: Context): Boolean {
        val p = Store.prefs(c)
        val plan = p.getString("nightPlan", "{}") ?: "{}"
        if (plan == "{}" || plan.isEmpty()) return false
        return System.currentTimeMillis() - p.getLong("nightPlanAt", 0L) < 14 * 3600000L
    }

    private fun minuteOf(t: Long): Int { val k = Calendar.getInstance(); k.timeInMillis = t; return k.get(Calendar.HOUR_OF_DAY) * 60 + k.get(Calendar.MINUTE) }
    private fun dowOf(t: Long): Int { val k = Calendar.getInstance(); k.timeInMillis = t; return k.get(Calendar.DAY_OF_WEEK) - 1 } // 0 = Sunday

    private fun hasDay(days: org.json.JSONArray, d: Int): Boolean {
        for (k in 0 until days.length()) if (days.optInt(k, -1) == d) return true
        return false
    }

    // inside the daily active hours and not inside any quiet time
    fun allowed(cfg: JSONObject, t: Long): Boolean {
        val m = minuteOf(t); val d = dowOf(t)
        val s = cfg.optInt("start", 540); val e = cfg.optInt("end", 1260)
        val inWin = if (s == e) true else if (s < e) (m >= s && m < e) else (m >= s || m < e)
        if (!inWin) return false
        val q = cfg.optJSONArray("quiet") ?: return true
        for (i in 0 until q.length()) {
            val r = q.optJSONObject(i) ?: continue
            val days = r.optJSONArray("days") ?: continue
            val f = r.optInt("from", 0); val to = r.optInt("to", 0)
            val hit = if (f == to) hasDay(days, d)
            else if (f < to) (hasDay(days, d) && m >= f && m < to)
            else ((hasDay(days, d) && m >= f) || (hasDay(days, (d + 6) % 7) && m < to))
            if (hit) return false
        }
        return true
    }

    private fun gapMs(cfg: JSONObject): Long {
        val lo = cfg.optInt("lo", 25).coerceIn(1, 600)
        val hi = maxOf(lo, cfg.optInt("hi", 35).coerceIn(1, 600))
        return ((lo + Math.random() * (hi - lo)) * 60000.0).toLong()
    }

    // a random gap after "from"; if that lands outside the allowed time, wait for the next allowed minute and add a gap again
    fun nextTime(cfg: JSONObject, from: Long): Long {
        var t = from + gapMs(cfg)
        var n = 0
        while (!allowed(cfg, t) && n < 40) {
            var u = (t / 60000L + 1) * 60000L
            var k = 0
            while (!allowed(cfg, u) && k < 14 * 24 * 60) { u += 60000L; k++ }
            if (k >= 14 * 24 * 60) return 0L
            t = u + gapMs(cfg)
            n++
        }
        return if (allowed(cfg, t)) t else 0L
    }

    private fun arm(c: Context, at: Long): String {
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        Store.prefs(c).edit().putLong("dayNext", at).apply()
        if (at <= 0L) { am.cancel(pi(c)); return "ok" }
        return try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c))
            "ok"
        } catch (e: SecurityException) {
            try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c)); "ok" } catch (e2: Exception) { "need-exact" }
        }
    }

    // the page sent new settings. Same settings as before: keep the planned time (opening the app never delays a cue)
    fun set(c: Context, json: String): String {
        val old = Store.prefs(c).getString("dayCfg", "") ?: ""
        val j = JSONObject(json)
        Store.prefs(c).edit().putString("dayCfg", json).apply()
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (!j.optBoolean("on", false)) { am.cancel(pi(c)); Store.prefs(c).edit().putLong("dayNext", 0L).apply(); return "off" }
        val now = System.currentTimeMillis()
        val keep = Store.prefs(c).getLong("dayNext", 0L)
        if (old == json && keep > now && allowed(j, keep)) return arm(c, keep)
        return arm(c, nextTime(j, now))
    }

    // after a restart or app update Android forgets the alarm: set it again
    fun restore(c: Context) {
        val j = cfg(c)
        if (!j.optBoolean("on", false)) return
        val now = System.currentTimeMillis()
        val keep = Store.prefs(c).getLong("dayNext", 0L)
        arm(c, if (keep > now && allowed(j, keep)) keep else nextTime(j, now))
    }

    fun fired(c: Context) {
        val j = cfg(c)
        if (!j.optBoolean("on", false)) { arm(c, 0L); return }
        val now = System.currentTimeMillis()
        arm(c, nextTime(j, now))
        if (!allowed(j, now) || held(c) || AlarmService.ringing) return
        try {
            val i = Intent(c, DayCueService::class.java)
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
        } catch (e: Exception) { NightService.err(c, "dayCue", e) }
    }
}

class DayCueReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        try { DayCue.fired(context) } catch (e: Exception) { NightService.err(context, "dayFired", e) }
    }
}

// Plays one cue. If other audio is playing: ask for audio focus 1 s before (apps usually pause or mute), play over
// the same volume the phone has (media volume is NOT raised), give focus back 1 s after. If nothing else is playing,
// media volume goes to max for the cue (like the night cues) and then comes back.
class DayCueService : Service() {
    private val h = Handler(Looper.getMainLooper())
    private var mp: MediaPlayer? = null
    private var focus: AudioFocusRequest? = null
    private var raised = false
    private var busy = false
    private var done = false

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        if (busy) return START_NOT_STICKY
        busy = true
        try { play() } catch (e: Exception) { NightService.err(this, "dayCue", e); finish() }
        return START_NOT_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel("daycue") == null) {
            val ch = NotificationChannel("daycue", "Daytime reality check", NotificationManager.IMPORTANCE_MIN)
            ch.setSound(null, null)
            nm.createNotificationChannel(ch)
        }
        val n = Notification.Builder(this, "daycue")
            .setSmallIcon(R.drawable.ic_fg)
            .setContentTitle("Reality check")
            .setContentText("Do a reality check now")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(9, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(9, n)
    }

    private fun play() {
        val cfg = DayCue.cfg(this)
        val cw = cfg.optJSONArray("cw")
        var pick = 0
        if (cw != null && cw.length() > 0) {
            var tot = 0.0
            for (i in 0 until cw.length()) tot += cw.optDouble(i, 0.0)
            var r = Math.random() * tot
            pick = cw.length() - 1
            for (i in 0 until cw.length()) { r -= cw.optDouble(i, 0.0); if (r <= 0) { pick = i; break } }
        }
        val f = Store.fileOf(this, "dc$pick")
        if (!f.exists()) { finish(); return }
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        // not during a phone call
        if (am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION || am.mode == AudioManager.MODE_RINGTONE) { finish(); return }
        val other = am.isMusicActive
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        if (other) {
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    val rq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attrs).setOnAudioFocusChangeListener { }.build()
                    focus = rq
                    am.requestAudioFocus(rq)
                }
            } catch (e: Exception) { }
        }
        val vol = cfg.optDouble("vol", 40.0).coerceIn(1.0, 100.0) / 100.0
        h.postDelayed({
            if (done) return@postDelayed
            try {
                val g = (vol * vol).toFloat().coerceIn(0f, 1f)
                if (!other) { MediaVol.max(this); raised = true }
                mp = MediaPlayer().apply {
                    setAudioAttributes(attrs)
                    setDataSource(f.absolutePath)
                    prepare()
                    setVolume(g, g)
                    setOnCompletionListener { h.postDelayed({ finish() }, if (other) 1000L else 0L) }
                    start()
                }
            } catch (e: Exception) { NightService.err(this, "dayCue", e); finish() }
        }, if (other) 1000L else MediaVol.btLead(this))
        // never hang around
        h.postDelayed({ finish() }, 40000L)
    }

    private fun finish() {
        if (done) return
        done = true
        h.removeCallbacksAndMessages(null)
        try { mp?.release() } catch (e: Exception) { }
        mp = null
        if (raised) { try { MediaVol.restore(this) } catch (e: Exception) { }; raised = false }
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= 26) focus?.let { am.abandonAudioFocusRequest(it) }
        } catch (e: Exception) { }
        try { stopForeground(true) } catch (e: Exception) { }
        stopSelf()
    }

    override fun onDestroy() {
        if (!done) { done = true; h.removeCallbacksAndMessages(null); try { mp?.release() } catch (e: Exception) { }; if (raised) { try { MediaVol.restore(this) } catch (e: Exception) { } } }
        super.onDestroy()
    }
}
