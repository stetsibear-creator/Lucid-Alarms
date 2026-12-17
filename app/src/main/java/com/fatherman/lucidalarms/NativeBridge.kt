package com.fatherman.lucidalarms

import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

// The web page calls these as window.LucidNative.*
class NativeBridge(private val act: Activity) {
    @JavascriptInterface
    fun status(): String {
        val am = act.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val nm = act.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val pm = act.getSystemService(Context.POWER_SERVICE) as PowerManager
        return JSONObject().apply {
            put("exact", Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms())
            put("notif", nm.areNotificationsEnabled())
            put("full", Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent())
            put("battery", pm.isIgnoringBatteryOptimizations(act.packageName))
            put("overlay", Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(act))
            put("ver", try { act.packageManager.getPackageInfo(act.packageName, 0).versionName } catch (e: Exception) { "" })
            put("batt", (act.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager).getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY))
            put("nextAt", Store.prefs(act).getLong("nextAt", 0L))
            put("dayNext", Store.prefs(act).getLong("dayNext", 0L))
            put("dayHold", DayCue.held(act))
            put("ringing", AlarmService.ringing)
            put("ringId", AlarmService.curId ?: "")
            put("count", Store.nightCount(act))
            val pr = Store.prefs(act)
            put("night", NightService.running)
            put("nReadings", NightService.readings)
            put("nMoves", NightService.moves)
            put("nLastMove", NightService.lastMove)
            put("nCues", NightService.cues)
            put("cueFile", Store.fileOf(act, "cue").exists())
            put("nErr", pr.getString("nErr", "") ?: "")
            put("nErrAt", pr.getLong("nErrAt", 0L))
        }.toString()
    }

    @JavascriptInterface
    fun scheduleTest(minutes: Double, fadeSec: Int): String {
        askNotifications()
        val at = System.currentTimeMillis() + (minutes * 60000).toLong()
        return Store.scheduleTest(act, at, fadeSec)
    }

    @JavascriptInterface
    fun cancelTest() { Store.cancelTest(act) }

    // ---- song files: the page renders each alarm's song (with its rise and fade) and sends it in pieces ----
    @JavascriptInterface
    fun fileBegin(id: String) {
        val f = File(Store.dir(act), Store.safe(id) + ".wav.part")
        FileOutputStream(f, false).close()
    }

    @JavascriptInterface
    fun fileChunk(id: String, b64: String): Boolean = try {
        val f = File(Store.dir(act), Store.safe(id) + ".wav.part")
        FileOutputStream(f, true).use { it.write(Base64.decode(b64, Base64.DEFAULT)) }
        true
    } catch (e: Exception) { false }

    @JavascriptInterface
    fun fileEnd(id: String): Long {
        val p = File(Store.dir(act), Store.safe(id) + ".wav.part")
        val f = Store.fileOf(act, id)
        f.delete()
        return if (p.renameTo(f)) f.length() else -1L
    }

    // every DEILD/WBTB alarm still waiting: [{id, at, kind, fade, loop}]
    @JavascriptInterface
    fun setSchedule(json: String): String {
        askNotifications()
        return try { Store.setNight(act, JSONArray(json)) } catch (e: Exception) { "bad" }
    }

    // daytime reality check cues: settings {on, start, end, lo, hi, vol, quiet:[{days,from,to}], cw, n}
    @JavascriptInterface
    fun setDay(json: String): String {
        return try { DayCue.set(act, json) } catch (e: Exception) { NightService.err(act, "setDay", e); "bad" }
    }

    // the night plan (cues, move settings, awake, pauses): starts or updates the night service
    @JavascriptInterface
    fun nightPlan(json: String): String {
        return try {
            JSONObject(json)
            Store.prefs(act).edit().putString("nightPlan", json).putLong("nightPlanAt", System.currentTimeMillis()).apply()
            val i = Intent(act, NightService::class.java).setAction(NightService.ACTION_PLAN)
            if (Build.VERSION.SDK_INT >= 26) act.startForegroundService(i) else act.startService(i)
            "ok"
        } catch (e: Exception) { NightService.err(act, "nightPlan", e); e.javaClass.simpleName }
    }

    // play one cue now through the phone (same path the night uses), to check it can be heard
    private var testPlayer: android.media.MediaPlayer? = null
    @JavascriptInterface
    fun testCue(v: Double): String = testFile("cue", v)

    // play a sound file the page just sent (Hear the cue), the same way the night plays cues
    @JavascriptInterface
    fun testFile(id: String, v: Double): String {
        val f = Store.fileOf(act, id)
        if (!f.exists()) return "nofile"
        return try {
            act.runOnUiThread {
                try {
                    testPlayer?.release()
                    testPlayer = android.media.MediaPlayer().apply {
                        setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        setDataSource(f.absolutePath); prepare()
                        val g = (v * v).toFloat().coerceIn(0f, 1f); setVolume(g, g)
                        setOnCompletionListener { MediaVol.restore(act) }
                        MediaVol.max(act); start()
                    }
                } catch (e: Exception) { NightService.err(act, "testCue", e) }
            }
            "ok"
        } catch (e: Exception) { "bad" }
    }

    @JavascriptInterface
    fun stopTestFile() {
        act.runOnUiThread {
            try { testPlayer?.release() } catch (e: Exception) { }
            testPlayer = null
            try { MediaVol.restore(act) } catch (e: Exception) { }
        }
    }

    // opens Samsung's Auto Blocker page (app com.samsung.android.rampart); if that cannot open, Security and privacy
    @JavascriptInterface
    fun openAutoBlocker(): String {
        val pm = act.packageManager
        val pk = "com.samsung.android.rampart"
        var i: Intent? = null
        var how = "none"
        try { val l = pm.getLaunchIntentForPackage(pk); if (l != null) { i = l; how = "app" } } catch (e: Exception) { }
        if (i == null) try {
            @Suppress("DEPRECATION")
            val acts = pm.getPackageInfo(pk, android.content.pm.PackageManager.GET_ACTIVITIES).activities?.filter { it.exported } ?: emptyList()
            val pick = acts.firstOrNull { it.name.contains("AutoBlocker", true) && it.name.contains("Setting", true) }
                ?: acts.firstOrNull { it.name.contains("AutoBlocker", true) }
                ?: acts.firstOrNull { it.name.contains("Setting", true) && !it.name.contains("Dialog", true) }
            if (pick != null) { i = Intent().setClassName(pk, pick.name); how = "page" }
        } catch (e: Exception) { }
        if (i == null) { i = Intent(Settings.ACTION_SECURITY_SETTINGS); how = "security" }
        val first = i!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        Reopen.grace()
        act.runOnUiThread {
            try { act.startActivity(first) } catch (e: Exception) {
                try { act.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e2: Exception) {
                    try { act.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e3: Exception) { }
                }
            }
        }
        return how
    }

    // opens a web page in the phone's browser (the page asks first; only https links)
    @JavascriptInterface
    fun openUrl(url: String) {
        if (!url.startsWith("https://")) return
        Reopen.grace()
        act.runOnUiThread {
            try { act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { }
        }
    }

    // "Hear it" tests: play the sound the way a real alarm does (alarm volume to max, then the old volume back)
    private var alarmTest: android.media.MediaPlayer? = null
    private fun endAlarmTest() {
        try { alarmTest?.release() } catch (e: Exception) { }
        alarmTest = null
        val p = Store.prefs(act)
        val sv = p.getInt("savedVolT", -1)
        if (sv >= 0) {
            try { (act.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager).setStreamVolume(android.media.AudioManager.STREAM_ALARM, sv, 0) } catch (e: Exception) { }
            p.edit().putInt("savedVolT", -1).apply()
        }
    }

    @JavascriptInterface
    fun testAlarm(id: String): String {
        if (AlarmService.ringing) return "busy"
        val f = Store.fileOf(act, id)
        if (!f.exists()) return "nofile"
        act.runOnUiThread {
            try {
                endAlarmTest()
                val am = act.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                val p = Store.prefs(act)
                if (p.getInt("savedVolT", -1) < 0) p.edit().putInt("savedVolT", am.getStreamVolume(android.media.AudioManager.STREAM_ALARM)).apply()
                am.setStreamVolume(android.media.AudioManager.STREAM_ALARM, am.getStreamMaxVolume(android.media.AudioManager.STREAM_ALARM), 0)
                alarmTest = android.media.MediaPlayer().apply {
                    setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ALARM).setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    setDataSource(f.absolutePath); prepare()
                    setOnCompletionListener { endAlarmTest() }
                    start()
                }
            } catch (e: Exception) { NightService.err(act, "testAlarm", e); endAlarmTest() }
        }
        return "ok"
    }

    // the page's lock: reopen the app every `sec` seconds while it is on
    @JavascriptInterface
    fun setLock(on: Boolean, sec: Int) {
        Store.prefs(act).edit().putBoolean("lockOn", on).putInt("lockSec", sec.coerceIn(1, 180)).apply()
        if (!on) act.runOnUiThread { Reopen.stop() }
    }

    @JavascriptInterface
    fun seekTestAlarm(ms: Int) { act.runOnUiThread { try { alarmTest?.seekTo(ms) } catch (e: Exception) { } } }

    @JavascriptInterface
    fun stopTestAlarm() { act.runOnUiThread { endAlarmTest() } }

    @JavascriptInterface
    fun nightEnd() {
        Store.prefs(act).edit().putString("natSess", "[]").putLong("silUntil", 0L).putBoolean("nAwake", false).putString("nightPlan", "{}").apply()
        if (Store.prefs(act).getBoolean("keepOn", false)) { keepService(NightService.ACTION_RESET); return }
        if (NightService.running) try { act.stopService(Intent(act, NightService::class.java)) } catch (e: Exception) { }
    }

    // the whole sleep session (Start until All finished): the service and its notification stay on
    @JavascriptInterface
    fun setKeep(on: Boolean) {
        Store.prefs(act).edit().putBoolean("keepOn", on).apply()
        if (on || NightService.running) keepService(NightService.ACTION_KEEP)
    }

    private fun keepService(action: String) {
        try {
            val i = Intent(act, NightService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= 26) act.startForegroundService(i) else act.startService(i)
        } catch (e: Exception) { NightService.err(act, "keep", e) }
    }

    // what rang / ended / was skipped since the last call
    @JavascriptInterface
    fun events(): String = Store.takeEvents(act)

    @JavascriptInterface
    fun stopRing() {
        if (!AlarmService.ringing) return
        try { act.startService(Intent(act, AlarmService::class.java).setAction(AlarmService.ACTION_STOP)) } catch (e: Exception) { }
    }

    @JavascriptInterface
    fun muteRing(ms: Double) {
        if (!AlarmService.ringing) return
        try { act.startService(Intent(act, AlarmService::class.java).setAction(AlarmService.ACTION_MUTE).putExtra("ms", ms.toLong())) } catch (e: Exception) { }
    }

    @JavascriptInterface
    fun openSetting(which: String) {
        Reopen.grace()
        act.runOnUiThread {
            val pkg = Uri.parse("package:" + act.packageName)
            val i = when (which) {
                "exact" -> if (Build.VERSION.SDK_INT >= 31) Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg) else null
                "notif" -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, act.packageName)
                "full" -> if (Build.VERSION.SDK_INT >= 34) Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkg) else null
                "battery" -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg)
                "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg)
                // Samsung Device care: the "Never auto sleeping apps" list
                "samsung" -> Intent("com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY")
                    .setPackage("com.samsung.android.lool").putExtra("activity_type", 2)
                else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
            }
            try { if (i != null) act.startActivity(i) else throw Exception() }
            catch (e: Exception) {
                try { act.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)) } catch (e2: Exception) { }
            }
        }
    }

    private fun askNotifications() {
        if (Build.VERSION.SDK_INT >= 33) act.runOnUiThread {
            try {
                if (act.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED)
                    act.requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 11)
            } catch (e: Exception) { }
        }
    }
}
