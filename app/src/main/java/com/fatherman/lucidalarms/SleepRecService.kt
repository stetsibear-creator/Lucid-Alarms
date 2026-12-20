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
import android.media.AudioFormat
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
        const val PRE = 40              // 2 s kept from before the sound began
        const val HANG = 60             // 3 s of quiet ends a clip
        const val MAXF = 800            // 40 s longest clip
        const val MAX_NIGHT = 100       // most clips saved per session
        const val KEEP_DAYS = 14L
        const val MAX_BYTES = 400L * 1024 * 1024
        @Volatile var running = false
        @Volatile var clips = 0
        @Volatile var err = ""
        @Volatile var quietUntil = 0L
        @Volatile var sens = 3
        @Volatile var from = 0L
        @Volatile private var stopFlag = false

        // called while a cue, catch sound or reminder plays, so those are not recorded as sleep sounds
        fun quiet(ms: Long) { val u = System.currentTimeMillis() + ms; if (u > quietUntil) quietUntil = u }

        fun micOk(c: Context): Boolean = Build.VERSION.SDK_INT < 23 || c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        fun dir(c: Context): File = File(Store.dir(c).parentFile, "clips").apply { mkdirs() }

        // the page's night plan carries rec: {on, sens, from}
        fun sync(c: Context, plan: JSONObject) {
            val r = plan.optJSONObject("rec")
            if (r != null && r.optBoolean("on", false)) {
                sens = r.optInt("sens", 3).coerceIn(1, 5)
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
            val out = ArrayList<JSONObject>()
            dir(c).listFiles { f -> f.name.endsWith(".json") }?.forEach { f ->
                try {
                    val o = JSONObject(f.readText())
                    val id = o.getString("id")
                    val w = File(f.parentFile, id + ".wav")
                    if (!w.exists()) return@forEach
                    out.add(JSONObject().put("id", id).put("t", o.getLong("t")).put("len", o.optDouble("len", 0.0)).put("peak", o.optDouble("peak", 0.0)).put("size", w.length()))
                } catch (e: Exception) { }
            }
            out.sortByDescending { it.getLong("t") }
            val a = JSONArray(); out.forEach { a.put(it) }
            return a
        }

        fun frames(c: Context, id: String): String = try { File(dir(c), Store.safe(id) + ".json").readText() } catch (e: Exception) { "" }

        fun delete(c: Context, id: String) {
            val s = Store.safe(id)
            File(dir(c), "$s.wav").delete(); File(dir(c), "$s.json").delete()
        }

        fun deleteAll(c: Context) { dir(c).listFiles()?.forEach { it.delete() } }

        // old clips go after 14 days; if the folder is still over 400 MB, the oldest go first
        fun tidy(c: Context) {
            try {
                val cut = System.currentTimeMillis() - KEEP_DAYS * 86400000L
                val fs = dir(c).listFiles { f -> f.name.endsWith(".wav") } ?: return
                fs.forEach { if (it.lastModified() < cut) delete(c, it.name.removeSuffix(".wav")) }
                var left = (dir(c).listFiles { f -> f.name.endsWith(".wav") } ?: return).sortedBy { it.lastModified() }.toMutableList()
                var tot = left.sumOf { it.length() }
                while (tot > MAX_BYTES && left.isNotEmpty()) { val f = left.removeAt(0); tot -= f.length(); delete(c, f.name.removeSuffix(".wav")) }
            } catch (e: Exception) { }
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
        var inClip = false
        var loudRun = 0
        var lastLoud = 0
        var active = 0
        var floor = -70.0
        var calib = 0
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
                val muted = now < quietUntil || now < from || Store.prefs(this).getBoolean("nAwake", false)
                // loudness (dB below full scale) and a zero-crossing count on the 8000 Hz copy
                var sum = 0.0
                for (i in 0 until FRAME) { val v = raw[i].toDouble(); sum += v * v }
                val lvl = 20 * log10(maxOf(sqrt(sum / FRAME), 1.0) / 32768.0)
                val d = ShortArray(FRAME / 2)
                for (i in d.indices) d[i] = ((raw[2 * i].toInt() + raw[2 * i + 1].toInt()) / 2).toShort()
                var zc = 0
                for (i in 1 until d.size) if ((d[i] >= 0) != (d[i - 1] >= 0)) zc++
                val fr = Fr(d, Math.round(lvl * 10).toInt(), Math.round(zc * 100.0 / d.size).toInt())
                val si = sens.coerceIn(1, 5) - 1
                val margin = doubleArrayOf(20.0, 16.0, 12.0, 9.0, 6.0)[si]
                val absMin = doubleArrayOf(-35.0, -40.0, -45.0, -48.0, -52.0)[si]
                // background level: drops fast, rises slowly; the first 5 s only measure it
                if (!inClip && !muted) {
                    if (calib < 100) { floor = if (calib == 0) lvl else floor * 0.9 + lvl * 0.1; calib++ }
                    else floor = if (lvl < floor) floor * 0.8 + lvl * 0.2 else floor + (lvl - floor) * 0.003
                }
                val loud = calib >= 100 && lvl > floor + margin && lvl > absMin
                if (!inClip) {
                    pre.addLast(fr); while (pre.size > PRE) pre.removeFirst()
                    if (!muted && loud) loudRun++ else loudRun = 0
                    if (loudRun >= 2 && clips < MAX_NIGHT) {
                        inClip = true; clip.clear(); clip.addAll(pre); clipStart = now - clip.size * 50L
                        lastLoud = clip.size; active = loudRun; peak = -100.0
                        clip.forEach { if (it.db / 10.0 > peak) peak = it.db / 10.0 }
                        loudRun = 0
                    }
                } else {
                    clip.add(fr)
                    if (lvl > peak) peak = lvl
                    if (!muted && lvl > floor + margin * 0.6 && lvl > absMin - 3) { lastLoud = clip.size; active++ }
                    val quietFor = clip.size - lastLoud
                    val tooLong = clip.size >= MAXF
                    if (muted || quietFor >= HANG || tooLong) {
                        save(clip, lastLoud, active, clipStart, peak, floor)
                        if (tooLong) floor = maxOf(floor, lvl - margin * 0.5)
                        inClip = false; clip.clear(); pre.clear(); loudRun = 0
                    }
                }
            }
            if (inClip && clip.isNotEmpty()) save(clip, lastLoud, active, clipStart, peak, floor)
        } finally {
            try { ar.stop() } catch (e: Exception) { }
            try { ar.release() } catch (e: Exception) { }
        }
    }

    // keep up to 1 s after the last loud frame; clips with under 0.2 s of real sound are thrown away
    private fun save(clip: List<Fr>, lastLoud: Int, active: Int, start: Long, peak: Double, floor: Double) {
        if (active < 4) return
        val n = minOf(clip.size, lastLoud + 20)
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
            val m = JSONObject().put("id", id).put("t", start).put("len", n * 0.05).put("peak", Math.round(peak * 10) / 10.0).put("floor", Math.round(floor * 10) / 10.0).put("db", db).put("zc", zc)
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
