package com.fatherman.lucidalarms

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// The list of alarms the phone itself will ring.
// Each item: id, at (ms), kind ("deild" | "wbtb" | "test"), fade (s), loop (ms, where WBTB repeats from).
// Only the earliest one is handed to Android; when it fires, the next one is set.
object Store {
    // Alarm data lives in "device-protected" storage, so it can be read right after a restart, before the first unlock
    private fun dp(c: Context): Context = if (android.os.Build.VERSION.SDK_INT >= 24) c.createDeviceProtectedStorageContext() else c
    @Volatile private var migrated = false
    private fun migrate(c: Context) {
        if (migrated || android.os.Build.VERSION.SDK_INT < 24) return
        val um = c.getSystemService(android.os.UserManager::class.java)
        if (um == null || !um.isUserUnlocked) return
        migrated = true
        val d = dp(c)
        try { d.moveSharedPreferencesFrom(c, "lucid") } catch (e: Exception) { }
        try {
            val old = File(c.applicationContext.filesDir, "alarms")
            if (old.isDirectory) {
                val nd = File(d.filesDir, "alarms").apply { mkdirs() }
                old.listFiles()?.forEach { f -> val t = File(nd, f.name); if (!f.renameTo(t)) { f.copyTo(t, true); f.delete() } }
                old.delete()
            }
        } catch (e: Exception) { }
    }
    fun prefs(c: Context): SharedPreferences { migrate(c); return dp(c).getSharedPreferences("lucid", Context.MODE_PRIVATE) }
    private val lock = Any()

    fun dir(c: Context): File { migrate(c); return File(dp(c).filesDir, "alarms").apply { mkdirs() } }
    fun safe(id: String): String = id.replace(Regex("[^A-Za-z0-9_]"), "")
    fun fileOf(c: Context, id: String): File = File(dir(c), safe(id) + ".wav")

    private fun opIntent(c: Context): PendingIntent = PendingIntent.getBroadcast(
        c, 1, Intent(c, AlarmReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    fun list(c: Context): JSONArray = try { JSONArray(prefs(c).getString("sched", "[]")) } catch (e: Exception) { JSONArray() }
    private fun save(c: Context, a: JSONArray) { prefs(c).edit().putString("sched", a.toString()).apply() }

    // setAlarmClock = a real alarm: exact, rings in Doze, shows the alarm icon in the status bar
    fun reschedule(c: Context): String { synchronized(lock) {
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val a = list(c)
        var first: JSONObject? = null
        for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (first == null || o.getLong("at") < first.getLong("at")) first = o }
        var test = 0L
        for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optString("kind") == "test") test = o.getLong("at") }
        prefs(c).edit().putLong("nextAt", test).apply()
        if (first == null) { am.cancel(opIntent(c)); return "ok" }
        if (android.os.Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) return "need-exact"
        val show = PendingIntent.getActivity(
            c, 2, Intent(c, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return try {
            am.setAlarmClock(AlarmManager.AlarmClockInfo(first.getLong("at"), show), opIntent(c))
            "ok"
        } catch (e: SecurityException) { "need-exact" }
    } }

    // The page sends every DEILD/WBTB alarm still waiting; this replaces them (a test alarm is kept).
    fun setNight(c: Context, items: JSONArray): String {
        synchronized(lock) {
            val keep = JSONArray()
            val old = list(c)
            for (i in 0 until old.length()) { val o = old.getJSONObject(i); if (o.optString("kind") == "test") keep.put(o) }
            for (i in 0 until items.length()) {
                val o = items.getJSONObject(i)
                keep.put(JSONObject().apply {
                    put("id", safe(o.getString("id"))); put("at", o.getLong("at"))
                    put("kind", if (o.optString("kind") == "wbtb") "wbtb" else "deild")
                    put("fade", o.optInt("fade", 0)); put("loop", o.optLong("loop", 0L))
                    put("recall", o.optBoolean("recall"))
                })
            }
            save(c, keep)
            cleanFiles(c, keep)
        }
        return reschedule(c)
    }

    private fun cleanFiles(c: Context, a: JSONArray) {
        val used = HashSet<String>()
        for (i in 0 until a.length()) used.add(safe(a.getJSONObject(i).optString("id")) + ".wav")
        AlarmService.curId?.let { used.add(safe(it) + ".wav") }
        used.add("cue.wav"); used.add("cue2.wav")
        dir(c).listFiles()?.forEach { f ->
            if (f.name !in used && !f.name.startsWith("dc") && !f.name.endsWith(".part") && System.currentTimeMillis() - f.lastModified() > 10 * 60 * 1000L) f.delete()
        }
    }

    fun scheduleTest(c: Context, at: Long, fadeSec: Int): String {
        synchronized(lock) {
            val a = list(c); val keep = JSONArray()
            for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optString("kind") != "test") keep.put(o) }
            keep.put(JSONObject().apply { put("id", "test"); put("at", at); put("kind", "test"); put("fade", fadeSec); put("loop", 0L) })
            save(c, keep)
        }
        return reschedule(c)
    }

    fun cancelTest(c: Context) {
        synchronized(lock) {
            val a = list(c); val keep = JSONArray()
            for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optString("kind") != "test") keep.put(o) }
            save(c, keep)
        }
        reschedule(c)
    }

    // Called when Android fires: takes out every alarm that is due now and sets the next one.
    fun takeDue(c: Context, now: Long): List<JSONObject> {
        val due = ArrayList<JSONObject>()
        synchronized(lock) {
            val a = list(c); val keep = JSONArray()
            for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.getLong("at") <= now + 3000) due.add(o) else keep.put(o) }
            save(c, keep)
        }
        reschedule(c)
        return due
    }

    // a due alarm goes back in the list at a later time (the phone moved just before it)
    fun putBack(c: Context, o: JSONObject) {
        synchronized(lock) { val a = list(c); a.put(o); save(c, a) }
        reschedule(c)
    }

    // alarms whose time passed long ago (the phone was off): remove and note why
    fun dropPast(c: Context, before: Long) {
        val gone = ArrayList<JSONObject>()
        synchronized(lock) {
            val a = list(c); val keep = JSONArray()
            for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.getLong("at") < before) gone.add(o) else keep.put(o) }
            save(c, keep)
        }
        gone.forEach { event(c, it.optString("id"), "skip", System.currentTimeMillis(), "off") }
    }

    fun nightCount(c: Context): Int {
        val a = list(c); var n = 0
        for (i in 0 until a.length()) if (a.getJSONObject(i).optString("kind") != "test") n++
        return n
    }

    // What happened, for the page to read: ring / end / skip
    fun event(c: Context, id: String?, ev: String, t: Long, how: String = "") {
        if (id == null || id == "test") return
        synchronized(lock) {
            val a = try { JSONArray(prefs(c).getString("events", "[]")) } catch (e: Exception) { JSONArray() }
            a.put(JSONObject().apply { put("id", id); put("ev", ev); put("t", t); put("how", how) })
            // keep it small if the page is not reading (cue and move notes are dropped first)
            var b = a
            if (b.length() > 300) {
                val k = JSONArray()
                for (i in 0 until b.length()) { val o = b.getJSONObject(i); val e = o.optString("ev"); if (e != "cue" && e != "move") k.put(o) }
                b = k
            }
            prefs(c).edit().putString("events", b.toString()).apply()
        }
    }

    fun takeEvents(c: Context): String = synchronized(lock) {
        val s = prefs(c).getString("events", "[]") ?: "[]"
        prefs(c).edit().putString("events", "[]").apply()
        s
    }
}
