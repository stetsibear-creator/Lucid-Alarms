package com.fatherman.lucidalarms

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.log10
import kotlin.math.sqrt

// Listens through the microphone while a sleep session runs and saves a short clip each time something loud happens
// (talking, snoring, a cough). Only loud moments are kept; nothing leaves the phone. The page labels each clip from
// the loudness / zero-crossing numbers saved next to it.
class SleepRecService : Service() {
    companion object {
        const val CH = "night"
        const val NID = 12
        const val RATE = 16000          // microphone rate; clips are saved at half of it (8000 Hz, mono, 16-bit)
        const val FRAME = 800           // 50 ms at 16000 Hz
        const val MAX_NIGHT = 100       // most clips saved per session
        const val KEEP_DAYS = 10L
        const val MAX_BYTES = 400L * 1024 * 1024
        @Volatile var running = false
        @Volatile var clips = 0
        @Volatile var err = ""
        @Volatile var quietUntil = 0L
        @Volatile var sens = 5
        @Volatile var keep = 7          // how quiet a sound can be and still keep a clip going (yellow line)
        @Volatile var from = 0L
        // clip settings in 50 ms frames (the page sends seconds)
        @Volatile var startFr = 2       // a sound must last this long to start a clip
        @Volatile var tailFr = 60       // a clip ends this long after the last sound; a new sound inside it extends the clip
        @Volatile var maxFr = 800       // longest clip
        @Volatile var preFr = 40        // kept from before the sound began
        @Volatile private var stopFlag = false

        // called while a cue, catch sound or reminder plays, so those are not recorded as sleep sounds
        fun quiet(ms: Long) { val u = System.currentTimeMillis() + ms; if (u > quietUntil) quietUntil = u }

        // the phone itself is making a sound: a call or ringing, a notification/alarm/system sound,
        // or another app's media player (needs Notification access). Checked at most every 250 ms.
        @Volatile private var pnAt = 0L
        @Volatile private var pnVal = false
        fun phoneNoise(c: Context): Boolean {
            val now = System.currentTimeMillis()
            if (now - pnAt < 250) return pnVal
            pnAt = now
            var v = false
            try {
                val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val m = am.mode
                if (m == AudioManager.MODE_RINGTONE || m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_IN_COMMUNICATION) v = true
                // media players are skipped here: this app's own page keeps a silent one playing all night
                if (!v && Build.VERSION.SDK_INT >= 26) for (p in am.activePlaybackConfigurations) {
                    val u = p.audioAttributes.usage
                    if (u != AudioAttributes.USAGE_MEDIA && u != AudioAttributes.USAGE_GAME && u != AudioAttributes.USAGE_UNKNOWN) { v = true; break }
                }
            } catch (e: Exception) { }
            if (!v) try {
                val msm = c.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                for (s in msm.getActiveSessions(NotifListener.comp(c))) {
                    if (s.packageName == c.packageName) continue
                    val st = s.playbackState?.state
                    if (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING) { v = true; break }
                }
            } catch (e: Exception) { }
            // I am using another app (screen on and unlocked): whatever the phone plays then is not a sleep sound
            if (!v) try {
                val pm = c.getSystemService(Context.POWER_SERVICE) as PowerManager
                val km = c.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
                if (!MainActivity.visible && pm.isInteractive && !km.isKeyguardLocked) v = true
            } catch (e: Exception) { }
            pnVal = v
            if (v) quiet(4000L)
            return v
        }

        // loudness of one 50 ms frame, dB below full scale
        fun frameLevel(raw: ShortArray): Double {
            var sum = 0.0
            for (i in 0 until FRAME) { val v = raw[i].toDouble(); sum += v * v }
            return 20 * log10(maxOf(sqrt(sum / FRAME), 1.0) / 32768.0)
        }

        // ---- test screen: the same detector, nothing is saved ----
        @Volatile private var testFlag = false
        @Volatile private var testPollAt = 0L
        @Volatile private var tLvl = -90.0
        @Volatile private var tFloor = -70.0
        @Volatile private var tTrig = -50.0
        @Volatile private var tLow = -53.0
        @Volatile private var tReady = false
        @Volatile private var tRec = false
        @Volatile private var tErr = ""
        private val tEv = ArrayList<JSONObject>()

        fun testStart(c: Context, cfg: String): String {
            if (!micOk(c)) return "nomic"
            if (running) return "busy"
            try { applyCfg(JSONObject(cfg)) } catch (e: Exception) { }
            if (testFlag) { testPollAt = System.currentTimeMillis(); return "ok" }
            testFlag = true; testPollAt = System.currentTimeMillis(); tErr = ""; tReady = false; tRec = false
            synchronized(tEv) { tEv.clear() }
            val c0 = c.applicationContext
            Thread { try { testLoop(c0) } catch (e: Throwable) { tErr = e.javaClass.simpleName } finally { testFlag = false; tRec = false } }.start()
            return "ok"
        }

        fun testCfg(cfg: String) { try { applyCfg(JSONObject(cfg)) } catch (e: Exception) { } }

        fun testStop() { testFlag = false }

        fun testPoll(): String {
            testPollAt = System.currentTimeMillis()
            val o = JSONObject().put("on", testFlag).put("lvl", tLvl).put("floor", tFloor).put("trig", tTrig).put("low", tLow).put("ready", tReady).put("rec", tRec).put("err", tErr)
            val a = JSONArray()
            synchronized(tEv) { tEv.forEach { a.put(it) }; tEv.clear() }
            return o.put("ev", a).toString()
        }

        @SuppressLint("MissingPermission")
        private fun testLoop(c0: Context) {
            val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val ar = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, RATE * 2))
            if (ar.state != AudioRecord.STATE_INITIALIZED) { tErr = "microphone busy"; try { ar.release() } catch (e: Exception) { }; return }
            ar.startRecording()
            val raw = ShortArray(FRAME)
            val det = Detector()
            val lv = ArrayDeque<Double>()
            var peak = -100.0
            try {
                while (testFlag && System.currentTimeMillis() - testPollAt < 6000) {
                    var got = 0
                    while (got < FRAME && testFlag) {
                        val k = ar.read(raw, got, FRAME - got)
                        if (k <= 0) { tErr = "read " + k; testFlag = false; break }
                        got += k
                    }
                    if (got < FRAME) break
                    val lvl = frameLevel(raw)
                    val wasIn = det.inClip
                    if (wasIn) { if (lvl > peak) peak = lvl } else { lv.addLast(lvl); while (lv.size > preFr) lv.removeFirst() }
                    val ev = det.step(lvl, phoneNoise(c0) || System.currentTimeMillis() < quietUntil, true)
                    tLvl = lvl; tFloor = det.floor; tTrig = det.trigger(); tLow = det.low(); tReady = det.ready(); tRec = det.inClip
                    if (ev == 1) { peak = -100.0; lv.forEach { if (it > peak) peak = it } }
                    else if (ev == 2) {
                        val o = JSONObject().put("len", det.keep() * 0.05).put("sound", det.active * 0.05).put("peak", Math.round(peak * 10) / 10.0).put("ok", det.active >= 4)
                        synchronized(tEv) { tEv.add(o) }
                        lv.clear()
                    }
                }
            } finally {
                try { ar.stop() } catch (e: Exception) { }
                try { ar.release() } catch (e: Exception) { }
            }
        }

        fun micOk(c: Context): Boolean = Build.VERSION.SDK_INT < 23 || c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        fun dir(c: Context): File = File(Store.dir(c).parentFile, "clips").apply { mkdirs() }

        private fun fr(r: JSONObject, k: String, def: Double, lo: Int, hi: Int): Int = Math.round(r.optDouble(k, def) / 0.05).toInt().coerceIn(lo, hi)

        // sensitivity and clip settings from the page (night plan or test screen), in seconds
        fun applyCfg(r: JSONObject) {
            sens = r.optInt("sens", sens).coerceIn(1, 10)
            keep = r.optInt("keep", keep).coerceIn(1, 10)
            startFr = fr(r, "start", 0.1, 1, 60)
            tailFr = fr(r, "tail", 3.0, 1, 1200)
            maxFr = fr(r, "max", 40.0, 100, 6000)
            preFr = maxOf(fr(r, "pre", 2.0, 10, 200), startFr + 2)
        }

        // the page's night plan carries rec: {on, sens, from, start, tail, max, pre}
        fun sync(c: Context, plan: JSONObject) {
            val r = plan.optJSONObject("rec")
            if (r != null && r.optBoolean("on", false)) {
                applyCfg(r)
                from = r.optLong("from", 0L)
                if (!running && micOk(c)) {
                    try {
                        err = ""; clips = 0
                        val i = Intent(c, SleepRecService::class.java)
                        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
                    } catch (e: Exception) { err = e.javaClass.simpleName }
                }
            } else if (running) stop(c)
        }

        fun stop(c: Context) { stopFlag = true; try { c.stopService(Intent(c, SleepRecService::class.java)) } catch (e: Exception) { } }

        // [{id, t, len, peak, size}] newest first, no frame data
        fun list(c: Context): JSONArray {
            tidy(c)
            val out = ArrayList<JSONObject>()
            dir(c).listFiles { f -> f.name.endsWith(".json") }?.forEach { f ->
                try {
                    val o = JSONObject(f.readText())
                    val id = o.getString("id")
                    val w = File(f.parentFile, id + ".wav")
                    if (!w.exists()) return@forEach
                    out.add(JSONObject().put("id", id).put("t", o.getLong("t")).put("len", o.optDouble("len", 0.0)).put("peak", o.optDouble("peak", 0.0)).put("size", w.length()).put("snd", o.optDouble("snd", -1.0)).put("lock", File(f.parentFile, id + ".lock").exists()))
                } catch (e: Exception) { }
            }
            out.sortByDescending { it.getLong("t") }
            val a = JSONArray(); out.forEach { a.put(it) }
            return a
        }

        fun frames(c: Context, id: String): String = try { File(dir(c), Store.safe(id) + ".json").readText() } catch (e: Exception) { "" }

        fun delete(c: Context, id: String) {
            val s = Store.safe(id)
            File(dir(c), "$s.wav").delete(); File(dir(c), "$s.json").delete(); File(dir(c), "$s.lock").delete()
        }

        fun locked(c: Context, id: String): Boolean = File(dir(c), Store.safe(id) + ".lock").exists()

        // a locked clip is kept for good: the 10-day clean-up and "Delete all" skip it
        fun setLock(c: Context, id: String, on: Boolean) {
            val f = File(dir(c), Store.safe(id) + ".lock")
            if (on) { if (File(dir(c), Store.safe(id) + ".wav").exists()) f.writeText("1") } else f.delete()
        }

        fun deleteAll(c: Context) {
            val d = dir(c)
            d.listFiles()?.forEach { f -> val id = f.name.substringBefore('.'); if (!File(d, "$id.lock").exists()) f.delete() }
        }

        // clips are deleted only after 10 days (locked ones never) or when I delete them; nothing else removes a clip
        fun tidy(c: Context) {
            try {
                val cut = System.currentTimeMillis() - KEEP_DAYS * 86400000L
                val fs = dir(c).listFiles { f -> f.name.endsWith(".wav") } ?: return
                fs.forEach { if (it.lastModified() < cut && !locked(c, it.name.removeSuffix(".wav"))) delete(c, it.name.removeSuffix(".wav")) }
            } catch (e: Exception) { }
        }
    }

    // the same detector runs the night recorder and the test screen
    internal class Detector {
        var floor = -70.0
        var calib = 0
        var loudRun = 0
        var inClip = false
        var n = 0
        var n0 = 0
        var lastLoud = 0
        var active = 0
        var preN = 0
        var endMute = false
        var deadline = 0    // the clip ends when it reaches this frame
        var quietRun = 0
        private val margins = doubleArrayOf(28.0, 24.0, 20.0, 16.0, 13.0, 10.0, 8.0, 6.0, 4.0, 3.0)
        private val absMins = doubleArrayOf(-28.0, -31.0, -35.0, -40.0, -43.0, -47.0, -51.0, -55.0, -58.0, -62.0)
        fun margin(): Double = margins[SleepRecService.sens.coerceIn(1, 10) - 1]
        fun absMin(): Double = absMins[SleepRecService.sens.coerceIn(1, 10) - 1]
        fun ready(): Boolean = calib >= 100
        fun trigger(): Double = maxOf(floor + margin(), absMin())
        // the lower line: once a clip runs, every sound that reaches it adds the chosen time; its own 1-10 setting
        fun low(): Double { val i = SleepRecService.keep.coerceIn(1, 10) - 1; return maxOf(floor + margins[i], absMins[i]) }
        // frames of the finished clip worth keeping
        fun keep(): Int = if (endMute) minOf(n, lastLoud + 10) else n
        // 0 = nothing, 1 = a clip began (it already holds n frames), 2 = the clip ended
        fun step(lvl: Double, muted: Boolean, canStart: Boolean): Int {
            val margin = margin(); val absMin = absMin()
            // background level: drops fast, rises slowly; the first 5 s only measure it
            if (!inClip && !muted) {
                if (calib < 100) { floor = if (calib == 0) lvl else floor * 0.9 + lvl * 0.1; calib++ }
                else floor = if (lvl < floor) floor * 0.8 + lvl * 0.2 else floor + (lvl - floor) * 0.003
            }
            val loud = calib >= 100 && lvl > floor + margin && lvl > absMin
            if (!inClip) {
                // sound heard while muted is never put in front of the next clip
                preN = if (muted) 0 else minOf(preN + 1, SleepRecService.preFr)
                loudRun = if (!muted && loud) loudRun + 1 else 0
                if (loudRun >= SleepRecService.startFr && canStart) {
                    inClip = true; n = preN; n0 = n; lastLoud = n; active = loudRun; loudRun = 0; deadline = n + SleepRecService.tailFr; quietRun = 0
                    return 1
                }
                return 0
            }
            n++
            val keepLvl = !muted && lvl > low()
            if (keepLvl) {
                active++
                // a new hit (after at least 0.5 s below the lower line) adds the chosen time to the end
                if (quietRun >= 10) deadline += SleepRecService.tailFr
                // a sound that goes on is never cut off
                if (deadline < n + SleepRecService.tailFr) deadline = n + SleepRecService.tailFr
                lastLoud = n; quietRun = 0
            } else quietRun++
            val tooLong = n >= SleepRecService.maxFr
            if (muted || tooLong || n >= deadline) {
                endMute = muted
                if (tooLong) floor = maxOf(floor, lvl - margin * 0.5)
                inClip = false; preN = 0; loudRun = 0
                return 2
            }
            return 0
        }
    }

    private class Fr(val s: ShortArray, val db: Int, val z: Int)

    private var wake: PowerManager.WakeLock? = null
    private var th: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try { goForeground() } catch (e: Exception) { err = "fg " + e.javaClass.simpleName; stopSelf(); return START_NOT_STICKY }
        if (!micOk(this)) { err = "no mic permission"; stopSelf(); return START_NOT_STICKY }
        if (th == null) {
            stopFlag = false
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lucid:rec").apply { setReferenceCounted(false); acquire(14 * 60 * 60 * 1000L) }
            running = true
            th = Thread { try { loop() } catch (e: Throwable) { err = e.javaClass.simpleName + " " + (e.message ?: "") } finally { running = false; th = null; try { stopSelf() } catch (e: Exception) { } } }.also { it.start() }
        }
        return START_NOT_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CH) == null) {
            val ch = NotificationChannel(CH, "Night running", NotificationManager.IMPORTANCE_LOW)
            ch.setSound(null, null); ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
        val open = PendingIntent.getActivity(this, 12, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_fg)
            .setContentTitle("Listening for sleep sounds")
            .setContentText("Loud sounds are saved as short clips on this phone.")
            .setOngoing(true)
            .setContentIntent(open)
            .build()
        if (Build.VERSION.SDK_INT >= 30) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) else startForeground(NID, n)
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        tidy(this)
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val ar = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, RATE * 2))
        if (ar.state != AudioRecord.STATE_INITIALIZED) { err = "microphone busy"; try { ar.release() } catch (e: Exception) { }; stopSelf(); return }
        ar.startRecording()
        val raw = ShortArray(FRAME)
        val pre = ArrayDeque<Fr>()
        val clip = ArrayList<Fr>()
        val det = Detector()
        var clipStart = 0L
        var peak = -100.0
        try {
            while (!stopFlag) {
                var got = 0
                while (got < FRAME && !stopFlag) {
                    val n = ar.read(raw, got, FRAME - got)
                    if (n <= 0) { err = "read " + n; stopFlag = true; break }
                    got += n
                }
                if (got < FRAME) break
                val now = System.currentTimeMillis()
                if (AlarmService.ringing) quiet(4000)
                val muted = phoneNoise(this) || now < quietUntil || now < from || Store.prefs(this).getBoolean("nAwake", false)
                // loudness (dB below full scale) and a zero-crossing count on the 8000 Hz copy
                val lvl = frameLevel(raw)
                val d = ShortArray(FRAME / 2)
                for (i in d.indices) d[i] = ((raw[2 * i].toInt() + raw[2 * i + 1].toInt()) / 2).toShort()
                var zc = 0
                for (i in 1 until d.size) if ((d[i] >= 0) != (d[i - 1] >= 0)) zc++
                if (!muted) GraphLog.sound(this, lvl)
                val fr = Fr(d, Math.round(lvl * 10).toInt(), Math.round(zc * 100.0 / d.size).toInt())
                val wasIn = det.inClip
                if (wasIn) { clip.add(fr); if (lvl > peak) peak = lvl }
                else { pre.addLast(fr); while (pre.size > preFr) pre.removeFirst() }
                if (muted && !wasIn) pre.clear()
                val ev = det.step(lvl, muted, clips < MAX_NIGHT)
                if (ev == 1) {
                    clip.clear(); clip.addAll(pre); clipStart = now - clip.size * 50L
                    peak = -100.0; clip.forEach { if (it.db / 10.0 > peak) peak = it.db / 10.0 }
                } else if (ev == 2) {
                    // cut off by a phone sound within 1.5 s of starting: most likely the phone's own sound
                    // the last 1.5 s before a phone sound was noticed can already hold its beginning: leave it out
                    if (!(det.endMute && det.n - det.n0 <= 30)) save(clip, if (det.endMute) minOf(det.keep(), det.n - 30) else det.keep(), det.active, clipStart, peak, det.floor)
                    clip.clear(); pre.clear()
                }
            }
            if (det.inClip && clip.isNotEmpty()) save(clip, minOf(clip.size, det.lastLoud + 10), det.active, clipStart, peak, det.floor)
        } finally {
            try { ar.stop() } catch (e: Exception) { }
            try { ar.release() } catch (e: Exception) { }
        }
    }

    // keepN frames are saved; clips with under 0.2 s of real sound are thrown away
    private fun save(clip: List<Fr>, keepN: Int, active: Int, start: Long, peak: Double, floor: Double) {
        if (active < 4) return
        // when the folder is full, new clips stop being saved; old ones are never deleted to make room
        if ((dir(this).listFiles() ?: emptyArray()).sumOf { it.length() } > MAX_BYTES) { err = "clip folder is full (400 MB)"; return }
        val n = minOf(clip.size, keepN)
        val id = start.toString()
        val dir = dir(this)
        try {
            val total = n * (FRAME / 2)
            val f = File(dir, "$id.wav.part")
            RandomAccessFile(f, "rw").use { w ->
                w.setLength(0)
                val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                h.put("RIFF".toByteArray()).putInt(36 + total * 2).put("WAVE".toByteArray()).put("fmt ".toByteArray()).putInt(16)
                    .putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16).put("data".toByteArray()).putInt(total * 2)
                w.write(h.array())
                val b = java.nio.ByteBuffer.allocate(total * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until n) for (s in clip[i].s) b.putShort(s)
                w.write(b.array())
            }
            val db = JSONArray(); val zc = JSONArray()
            for (i in 0 until n) { db.put(clip[i].db); zc.put(clip[i].z) }
            val m = JSONObject().put("id", id).put("t", start).put("len", n * 0.05).put("snd", Math.round(active * 5.0) / 100.0).put("peak", Math.round(peak * 10) / 10.0).put("floor", Math.round(floor * 10) / 10.0).put("db", db).put("zc", zc)
            File(dir, "$id.json").writeText(m.toString())
            File(dir, "$id.wav").delete()
            if (f.renameTo(File(dir, "$id.wav"))) { clips++; tidy(this) } else { File(dir, "$id.json").delete() }
        } catch (e: Exception) { err = "save " + e.javaClass.simpleName; try { File(dir, "$id.wav.part").delete() } catch (x: Exception) { } }
    }

    override fun onDestroy() {
        stopFlag = true
        try { if (wake?.isHeld == true) wake?.release() } catch (e: Exception) { }
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
        super.onDestroy()
    }
}
