package com.fatherman.lucidalarms

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.sqrt

// Runs all night while alarms or cues are set, so it keeps working with the screen off:
// plays the dream cues (practice, after each DEILD alarm, after WBTB, cue-only session)
// and senses phone moves (stops a ringing DEILD alarm, quiets WBTB, delays alarms, pauses cues).
// Same rules as the page; the page sends the plan, the phone does the timing.
class NightService : Service(), SensorEventListener {
    companion object {
        const val ACTION_PLAN = "com.fatherman.lucidalarms.PLAN"
        const val ACTION_RESET = "com.fatherman.lucidalarms.RESET"
        const val ACTION_KEEP = "com.fatherman.lucidalarms.KEEP"
        const val CH = "night"
        const val NID = 8
        @Volatile var running = false
        @Volatile var lastMove = 0L
        // for the checks on the Locked alarm test card
        @Volatile var readings = 0L
        @Volatile var moves = 0
        @Volatile var cues = 0
        @Volatile var startedAt = 0L
        fun err(c: Context, where: String, e: Throwable) {
            try { Store.prefs(c).edit().putString("nErr", where + ": " + e.javaClass.simpleName + " " + (e.message ?: "")).putLong("nErrAt", System.currentTimeMillis()).apply() } catch (x: Exception) { }
        }
        private var inst: WeakReference<NightService>? = null

        // called by AlarmService (main thread) when an alarm ends
        fun alarmEnded(c: Context, kind: String, how: String, t: Long) {
            if (kind == "wbtb" && how == "turnoff") Store.prefs(c).edit().putBoolean("nAwake", true).putLong("nAwakeAt", t).putBoolean("nRecall", AlarmService.curRecall).apply()
            if (kind == "deild" && how != "cut") { inst?.get()?.addSession(t); SleepRecService.quiet(5 * 60000L) }
        }

        fun plan(c: Context): JSONObject = try { JSONObject(Store.prefs(c).getString("nightPlan", "{}")) } catch (e: Exception) { JSONObject() }
        fun moveMin(c: Context, kind: String): Double = plan(c).optDouble(if (kind == "wbtb") "regMove" else "deildMove", 0.0)
    }

    private class Sess(val start: Long, val end: Long, var next: Long, val page: Boolean)

    private val h = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var sm: SensorManager? = null
    private var lastAcc = -1.0
    private var lastMoveEvent = 0L
    private var lastMoveSaved = 0L
    private val sessions = ArrayList<Sess>()
    private var lastTrainAt = 0L
    private var coGap = 0
    private var coNext = 0L
    private val played = HashSet<Long>()
    private val catchDone = HashSet<Long>()
    private var lastCatch = 0L
    private var cuePlayer: MediaPlayer? = null
    private var cfg = JSONObject()
    @Volatile private var thr = 1.0
    // notes reminder: its own movement size, at most once every 5 min
    @Volatile private var rThr = 0.0
    private var lastRemind = 0L
    // WBTB stay-up time over: one notification per stay-up
    private var awakeNoteFor = 0L
    private var remPlayer: MediaPlayer? = null
    // silence after a shake: no alarm or cue begins before silentUntil
    private var silentUntil = 0L
    private var ignoreUntil = 0L
    private var silSeen = 0L
    private var silSaved = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try { goForeground() } catch (e: Exception) { err(this, "start", e) }
        try { init() } catch (e: Exception) { err(this, "init", e) }
        // the night was ended but the dream notes screen is still open: forget the night, keep running
        if (intent?.action == ACTION_RESET) { sessions.clear(); saveSessions(); silentUntil = 0L; coGap = 0 }
        // the phone restarted this service after the app was closed: keep reopening the app if that is on
        if (intent == null) try { if (Store.prefs(this).getBoolean("lockOn", false)) Reopen.hidden(applicationContext) } catch (e: Exception) { err(this, "sticky", e) }
        try { applyPlan() } catch (e: Exception) { err(this, "plan", e) }
        return START_STICKY
    }

    private fun init() {
        if (!running) {
            readings = 0; moves = 0; cues = 0; startedAt = System.currentTimeMillis()
            running = true
            inst = WeakReference(this)
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lucid:night").apply { setReferenceCounted(false); acquire(14 * 60 * 60 * 1000L) }
            lastMove = Store.prefs(this).getLong("lastMove", 0L)
            silentUntil = Store.prefs(this).getLong("silUntil", 0L)
            silSeen = Store.prefs(this).getLong("silSeen", 0L)
            loadSessions()
            sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
            sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                // about 50 readings a second, handed over in batches of up to 1 s to save battery
                sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, 1_000_000)
            }
            h.post(tick)
        }
    }

    // swiping the app away in the recent apps screen: the night keeps running and the app comes back
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        try { if (Store.prefs(this).getBoolean("lockOn", false)) Reopen.hidden(applicationContext) } catch (e: Exception) { err(this, "taskRemoved", e) }
    }

    private fun keepOn() = Store.prefs(this).getBoolean("keepOn", false)

    private fun note(): Notification {
        val open = PendingIntent.getActivity(this, 6, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_fg)
            .setContentTitle("Lucid Alarms is on")
            .setContentText("Your sleep session is still running. Tap to go back to it.")
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    // newer Android lets you swipe this notification away: put it back
    private var lastNoteCheck = 0L
    private fun noteBack(now: Long) {
        if (now - lastNoteCheck < 15000) return
        lastNoteCheck = now
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.activeNotifications.none { it.id == NID }) nm.notify(NID, note())
        } catch (e: Exception) { }
    }

    private fun goForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CH) == null) {
            val ch = NotificationChannel(CH, "Night running", NotificationManager.IMPORTANCE_LOW)
            ch.setSound(null, null); ch.setShowBadge(false)
            ch.description = "Shows while a sleep session is running"
            nm.createNotificationChannel(ch)
        }
        val n = note()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(NID, n)
    }

    // ---- the plan from the page ----
    private fun applyPlan() {
        val p = plan(this)
        cfg = p; thr = p.optDouble("thr", 1.0); rThr = p.optDouble("rThr", 0.0)
        // the slider on the night screen was moved by hand: use its value, and ignore shakes for 15 s
        // movement is ignored for a while after Start (1 min) and after I drag the slider (30 s)
        ignoreUntil = maxOf(ignoreUntil, p.optLong("ign", 0L))
        val ss = p.optLong("silSet", 0L)
        if (ss > 0 && ss != silSeen) {
            silSeen = ss; silentUntil = p.optLong("silVal", 0L); ignoreUntil = maxOf(ignoreUntil, ss + 30000L)
            Store.prefs(this).edit().putLong("silUntil", silentUntil).putLong("silSeen", ss).apply()
        }
        val now = System.currentTimeMillis()
        // page-made sessions (after WBTB) replace the old page-made ones; phone-made ones stay
        val keep = sessions.filter { !it.page }.toMutableList()
        val ps = p.optJSONArray("sess") ?: JSONArray()
        for (i in 0 until ps.length()) {
            val a = ps.getJSONArray(i); val st = a.getLong(0); val en = a.getLong(1)
            val old = sessions.firstOrNull { it.page && it.start == st && it.end == en }
            keep.add(Sess(st, en, old?.next ?: st, true))
        }
        sessions.clear(); sessions.addAll(keep)
        saveSessions()
        if (p.has("awake")) Store.prefs(this).edit().putBoolean("nAwake", p.optBoolean("awake")).apply()
        if (p.has("awake") && !p.optBoolean("awake")) { awakeNoteFor = 0L; try { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(10) } catch (e: Exception) { } }
        val g = p.optInt("cueOnly", 0)
        if (g > 0 && coGap == 0) coNext = now + 1500
        coGap = g
    }

    private fun addSession(t: Long) {
        val p = cfg
        if (!p.optBoolean("cueOn", false)) return
        if (!p.optBoolean("delayOn", true)) return
        val start = t + (p.optDouble("delay", 10.0) * 60000).toLong()
        var nextT = Long.MAX_VALUE
        val a = Store.list(this)
        for (i in 0 until a.length()) { val o = a.getJSONObject(i); val at = o.getLong("at"); if (o.optString("kind") != "test" && at > t && at < nextT) nextT = at }
        val d0 = p.optDouble("dur", 60.0)
        val lo = p.optDouble("durLo", d0); val hi = p.optDouble("durHi", d0)
        val asleepMin = (p.optDouble("base", 0.0) + (t - p.optLong("t0", t)).toDouble()) / 60000.0
        val dur = lo + (hi - lo) * ((asleepMin - 90.0) / 360.0).coerceIn(0.0, 1.0)
        val end = minOf(start + (dur * 60000).toLong(), if (nextT == Long.MAX_VALUE) Long.MAX_VALUE else nextT - 30000L)
        if (end > start + 30000L) { sessions.add(Sess(start, end, start, false)); saveSessions() }
    }

    private fun saveSessions() {
        val a = JSONArray()
        sessions.forEach { a.put(JSONArray().put(it.start).put(it.end).put(it.next).put(it.page)) }
        Store.prefs(this).edit().putString("natSess", a.toString()).apply()
    }

    private fun loadSessions() {
        sessions.clear()
        try {
            val a = JSONArray(Store.prefs(this).getString("natSess", "[]"))
            for (i in 0 until a.length()) { val s = a.getJSONArray(i); sessions.add(Sess(s.getLong(0), s.getLong(1), s.getLong(2), s.getBoolean(3))) }
        } catch (e: Exception) { }
    }

    // ---- once a second: which cue is due ----
    private val tick = object : Runnable {
        override fun run() {
            try { step(System.currentTimeMillis()) } catch (e: Exception) { err(this@NightService, "tick", e) }
            if (running) noteBack(System.currentTimeMillis())
            if (running) h.postDelayed(this, 1000)
        }
    }

    private fun rnd(p: JSONObject): Double { val lo = p.optDouble("lo", .57); val hi = p.optDouble("hi", 1.43); return lo + Math.random() * (hi - lo) }

    private fun step(now: Long) {
        val p = cfg
        val vol = p.optDouble("vol", .3)
        val ring = AlarmService.ringing
        val awake = Store.prefs(this).getBoolean("nAwake", false)
        val cueOff = p.optBoolean("cueOff", false)
        // WBTB: the stay-up time is over
        val aEnd = p.optLong("awakeEnd", 0L)
        if (awake && aEnd > 0 && now >= aEnd && awakeNoteFor != aEnd) {
            awakeNoteFor = aEnd
            h.post { try { awakeOver() } catch (e: Exception) { err(this, "awakeOver", e) } }
        }
        // cue-only session: random gaps, ignores phone moves
        if (coGap > 0) {
            if (now >= coNext) {
                if (!cueOff && !ring) play(vol, "train")
                coNext = now + (maxOf(15, coGap) * rnd(p) * 1000).toLong()
            }
            return
        }
        val paused = now < p.optLong("pausedUntil", 0L) || now < silentUntil
        val cueOn = p.optBoolean("cueOn", false)
        // practice while falling asleep: planned times; a cue more than 20 s late is skipped
        val tr = p.optJSONArray("train") ?: JSONArray()
        for (i in 0 until tr.length()) {
            val at = tr.getLong(i)
            if (at <= lastTrainAt || at > now) continue
            lastTrainAt = at
            if (now - at > 20000 || ring || awake || cueOff) continue
            // practice cues rise from the quiet handle (first cue) to the loud handle (last cue)
            val first = tr.getLong(0)
            val span = tr.getLong(tr.length() - 1) - first
            val fr = if (span > 0) ((at - first).toDouble() / span).coerceIn(0.0, 1.0) else 0.0
            val r0 = p.optDouble("ramp0", .6)
            play(minOf(1.0, vol * (r0 + (1 - r0) * fr)), "train")
        }
        // extra single cues
        val ex = p.optJSONArray("extra") ?: JSONArray()
        for (i in 0 until ex.length()) {
            val at = ex.getLong(i)
            if (at > now || at in played) continue
            played.add(at)
            if (now - at < 60000 && !paused && !ring && !awake && !cueOff && cueOn) play(vol, "night")
            else if (now - at < 60000 && paused && p.optBoolean("test", false) && !ring && !awake && !cueOff && cueOn) Beep.play()
        }
        // sleep-onset catches: the page plans the times; movement silence, a ringing alarm or being up skips one
        val ca = p.optJSONArray("catches") ?: JSONArray()
        if (p.optBoolean("catchOk", false)) for (i in 0 until ca.length()) {
            val at = ca.getLong(i)
            if (at > now || at in catchDone) continue
            catchDone.add(at)
            if (now - at < 60000 && now >= silentUntil && !ring && !awake) playCatch(p.optDouble("catchVol", .25), at)
        }
        // sessions after alarms: softer at first, rising to the set volume; pause after a phone move
        if (cueOn && !cueOff && !awake && !paused && !ring) {
            val movePause = (p.optDouble("cueMove", 5.0) * 60000).toLong()
            val ramp0 = p.optDouble("ramp0", .6)
            val gap = p.optDouble("gap", 30.0)
            var changed = false
            for (s in sessions) {
                if (now < s.start || now >= s.end) continue
                if (lastMove > 0 && now - lastMove < movePause) continue
                if (now >= s.next) {
                    val fr = ((now - s.start).toDouble() / maxOf(1L, s.end - s.start)).coerceIn(0.0, 1.0)
                    play(minOf(1.0, vol * (ramp0 + (1 - ramp0) * fr)), "night")
                    s.next = now + (gap * rnd(p) * 1000).toLong()
                    changed = true
                }
            }
            if (changed) saveSessions()
        } else if (p.optBoolean("test", false) && cueOn && !cueOff && !awake && !ring && paused) {
            // Test: a beep with no cue after it = the cue was silenced by movement
            val gap = p.optDouble("gap", 30.0)
            var changed = false
            for (s in sessions) {
                if (now < s.start || now >= s.end) continue
                if (now >= s.next) { Beep.play(); s.next = now + (gap * rnd(p) * 1000).toLong(); changed = true }
            }
            if (changed) saveSessions()
        }
        // nothing left to do tonight: stop to save battery
        val trainLeft = (0 until tr.length()).any { tr.getLong(it) > now }
        val sessLeft = sessions.any { it.end > now }
        val catchLeft = (0 until ca.length()).any { ca.getLong(it) > now }
        if (!ring && !awake && !trainLeft && !sessLeft && !catchLeft && Store.nightCount(this) == 0 && !p.optBoolean("remind", false) && !keepOn()) end()
    }

    // the cue file is made by the page at full strength; volume here matches the page (strength x strength)
    private fun play(v: Double, kind: String) {
        if (cfg.optBoolean("test", false)) { Beep.play(); h.postDelayed({ playNow(v, kind) }, 700) } else playNow(v, kind)
    }

    private fun playNow(v: Double, kind: String) {
        // a mix plays the rare cue about 15% of the time
        // tonight's volume bar (1.0 = as set)
        val k = cfg.optDouble("alm", 1.0).let { if (it.isNaN()) 1.0 else it.coerceIn(0.2, 2.0) }
        val mix = cfg.optDouble("mix", 0.0)
        val f2 = Store.fileOf(this, "cue2")
        var f = if (mix > 0 && f2.exists() && Math.random() < mix) f2 else Store.fileOf(this, "cue")
        // up to 4 cue sounds, each with its own share (a random slot is split evenly over its list)
        // practice cues (kind "train") use their own shares, which leave out reality-check sounds
        val tw = if (kind == "train") cfg.optJSONArray("tw") else null
        val cw = if (tw != null && tw.length() > 0) tw else cfg.optJSONArray("cw")
        if (cw != null && cw.length() > 0) {
            var tot = 0.0
            for (i in 0 until cw.length()) tot += cw.optDouble(i, 0.0)
            var r = Math.random() * tot
            var pick = cw.length() - 1
            for (i in 0 until cw.length()) { r -= cw.optDouble(i, 0.0); if (r <= 0) { pick = i; break } }
            val fc = Store.fileOf(this, "cf$pick")
            if (fc.exists()) f = fc
        }
        if (!f.exists()) return
        try { cuePlayer?.release() } catch (e: Exception) { }
        cuePlayer = try {
            MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                setDataSource(f.absolutePath)
                prepare()
                val g = (v * v * k * k).toFloat().coerceIn(0f, 1f)
                setVolume(g, g)
                setOnCompletionListener { mp -> try { mp.release() } catch (e: Exception) { }; if (cuePlayer === mp) cuePlayer = null; MediaVol.restore(this@NightService) }
                MediaVol.max(this@NightService)
                val lead = MediaVol.btLead(this@NightService)
                SleepRecService.quiet(duration + lead + 3000L)
                val mp0 = this
                if (lead > 0) h.postDelayed({ try { mp0.start() } catch (e: Exception) { } }, lead) else start()
            }
        } catch (e: Exception) { err(this, "cue", e); null }
        cues++
        Store.event(this, "cue", "cue", System.currentTimeMillis(), kind)
    }

    // the catch prompt: its own file (made by the page with a soft fade-in) and its own volume
    private fun playCatch(v: Double, at: Long) {
        val f = Store.fileOf(this, "catch")
        if (!f.exists()) return
        try { cuePlayer?.release() } catch (e: Exception) { }
        cuePlayer = try {
            MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                setDataSource(f.absolutePath)
                prepare()
                val g = (v * v).toFloat().coerceIn(0f, 1f)
                setVolume(g, g)
                setOnCompletionListener { mp -> try { mp.release() } catch (e: Exception) { }; if (cuePlayer === mp) cuePlayer = null; MediaVol.restore(this@NightService) }
                MediaVol.max(this@NightService)
                val lead = MediaVol.btLead(this@NightService)
                SleepRecService.quiet(duration + lead + 3000L)
                val mp0 = this
                if (lead > 0) h.postDelayed({ try { mp0.start() } catch (e: Exception) { } }, lead) else start()
            }
        } catch (e: Exception) { err(this, "catch", e); null }
        lastCatch = System.currentTimeMillis()
        Store.event(this, "catch", "catch", lastCatch, at.toString())
    }

    // ---- phone moves ----
    override fun onSensorChanged(e: SensorEvent) {
        readings++
        val m = sqrt((e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble())
        if (lastAcc >= 0) {
            val d = abs(m - lastAcc)
            if (!AlarmService.ringing) GraphLog.move(this, d)
            if (d > thr) onMove(System.currentTimeMillis())
            if (rThr > 0 && d > rThr && cfg.optBoolean("remind", false)) onRemind(System.currentTimeMillis())
        }
        lastAcc = m
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    private fun onMove(now: Long) {
        if (now - lastMove > 1500) moves++
        lastMove = now
        if (now - lastMoveSaved > 5000) { lastMoveSaved = now; Store.prefs(this).edit().putLong("lastMove", now).apply() }
        if (now - lastMoveEvent > 5000) { lastMoveEvent = now; Store.event(this, "move", "move", now) }
        // a shake starts the silence (a ringing alarm keeps ringing until turned off)
        val sil = cfg.optDouble("sil", 0.0)
        // not while falling asleep (before t0) or up for WBTB
        val fallingAsleep = !cfg.optBoolean("test", false) && (now < cfg.optLong("t0", 0L) || Store.prefs(this).getBoolean("nAwake", false))
        if (sil > 0 && !fallingAsleep && now >= ignoreUntil && now - lastCatch > 120000) {
            val full = (sil * 60000).toLong()
            val u = now + full
            // refill only once the silence has drained below 66% full
            if (silentUntil - now <= full * 0.66 && u > silentUntil) {
                silentUntil = u
                silSaved = now; Store.prefs(this).edit().putLong("silUntil", u).apply()
            }
        }
    }

    // ---- notes reminder: soft chime, gentle buzz, a notification that opens Notes ----
    private fun onRemind(now: Long) {
        if (now < ignoreUntil || now - lastCatch < 180000 || now - lastRemind < (cfg.optDouble("rGap", 5.0).coerceIn(1.0, 60.0) * 60000).toLong() || AlarmService.ringing) return
        lastRemind = now
        h.post {
            try { remindNow() } catch (e: Exception) { err(this, "remind", e) }
        }
    }

    // ---- WBTB stay-up time over: a notification and a buzz, tap opens the app ----
    private fun awakeOver() {
        SleepRecService.quiet(4000)
        try {
            val vib = if (Build.VERSION.SDK_INT >= 31) (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
                else @Suppress("DEPRECATION") (getSystemService(Context.VIBRATOR_SERVICE) as Vibrator)
            vib.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 300, 200, 300), intArrayOf(0, 200, 0, 200), -1))
        } catch (e: Exception) { }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel("awakeover") == null) {
            val ch = NotificationChannel("awakeover", "Stay-up time over", NotificationManager.IMPORTANCE_HIGH)
            ch.setShowBadge(false)
            ch.description = "Tells you when the WBTB stay-up time is over"
            nm.createNotificationChannel(ch)
        }
        val open = PendingIntent.getActivity(this, 10, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "awakeover")
            .setSmallIcon(R.drawable.ic_fg)
            .setContentTitle("Stay-up time is over")
            .setContentText("Time to go back to bed. Tap to open the app.")
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        try { nm.notify(10, n) } catch (e: Exception) { err(this, "awakeOverNote", e) }
        Store.event(this, "awake", "awakeover", System.currentTimeMillis())
    }

    private fun remindNow() {
        SleepRecService.quiet(6000)
        val f = Store.fileOf(this, "remind")
        if (f.exists()) {
            try { remPlayer?.release() } catch (e: Exception) { }
            remPlayer = try {
                MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    setDataSource(f.absolutePath)
                    prepare()
                    SleepRecService.quiet(this.duration + 3000L)
                    val v = cfg.optDouble("rVol", 0.4); val g = (v * v).toFloat().coerceIn(0f, 1f)
                    setVolume(g, g)
                    setOnCompletionListener { mp -> try { mp.release() } catch (e: Exception) { }; if (remPlayer === mp) remPlayer = null; MediaVol.restore(this@NightService) }
                    MediaVol.max(this@NightService)
                    val lead = MediaVol.btLead(this@NightService)
                    if (lead > 0) { SleepRecService.quiet(this.duration + lead + 3000L); val mp0 = this; h.postDelayed({ try { mp0.start() } catch (e: Exception) { } }, lead) } else start()
                }
            } catch (e: Exception) { err(this, "remindSound", e); null }
        }
        try {
            val vib = if (Build.VERSION.SDK_INT >= 31) (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
                else @Suppress("DEPRECATION") (getSystemService(Context.VIBRATOR_SERVICE) as Vibrator)
            vib.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 90, 160, 90), intArrayOf(0, 90, 0, 90), -1))
        } catch (e: Exception) { }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel("remind") == null) {
            val ch = NotificationChannel("remind", "Notes reminder", NotificationManager.IMPORTANCE_HIGH)
            ch.setSound(null, null); ch.enableVibration(false); ch.setShowBadge(false)
            ch.description = "Reminds you to write your dreams when you move"
            nm.createNotificationChannel(ch)
        }
        val open = PendingIntent.getActivity(this, 9, Intent(this, MainActivity::class.java).putExtra("notes", true).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "remind")
            .setSmallIcon(R.drawable.ic_fg)
            .setContentTitle("Write down your dream")
            .setContentText("Tap to open Notes")
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        try { nm.notify(9, n) } catch (e: Exception) { err(this, "remindNote", e) }
        Store.event(this, "remind", "remind", System.currentTimeMillis())
    }

    fun end() {
        if (!running) return
        running = false
        h.removeCallbacksAndMessages(null)
        try { sm?.unregisterListener(this) } catch (e: Exception) { }
        try { cuePlayer?.release() } catch (e: Exception) { }
        cuePlayer = null
        try { remPlayer?.release() } catch (e: Exception) { }
        remPlayer = null
        MediaVol.restore(this)
        try { if (wake?.isHeld == true) wake?.release() } catch (e: Exception) { }
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        end()
        if (inst?.get() === this) inst = null
        super.onDestroy()
    }
}
