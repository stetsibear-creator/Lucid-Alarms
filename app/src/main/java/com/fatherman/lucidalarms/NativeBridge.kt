package com.fatherman.lucidalarms

import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

// The web page calls these as window.LucidNative.*
class NativeBridge(private val act: Activity) {
    // the writing timer on Dream notes: the phone rings it at `at` (ms since 1970)
    @JavascriptInterface
    fun timerSet(at: Double): String = try { TimerService.set(act, at.toLong()); "ok" } catch (e: Exception) { NightService.err(act, "timerSet", e); "no" }

    @JavascriptInterface
    fun timerStop() { try { TimerService.cancel(act) } catch (e: Exception) { } }

    @JavascriptInterface
    fun openUpdate() {
        act.runOnUiThread {
            try { act.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(Version.download(Version.newest(act))))) }
            catch (e: Exception) { android.widget.Toast.makeText(act, "No browser found to download with", android.widget.Toast.LENGTH_LONG).show() }
        }
    }

    @JavascriptInterface
    fun openSecurity() {
        act.runOnUiThread {
            try { act.startActivity(Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS)) }
            catch (e: Exception) { android.widget.Toast.makeText(act, "Open Settings, then Security and privacy", android.widget.Toast.LENGTH_LONG).show() }
        }
    }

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
            put("verLabel", Version.current(act))
            put("verOld", Version.old(act))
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
            put("mic", SleepRecService.micOk(act))
            put("listen", NotifListener.ok(act))
            put("rec", SleepRecService.running)
            put("recN", SleepRecService.clips)
            put("recErr", SleepRecService.err)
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
            val pj = JSONObject(json)
            Store.prefs(act).edit().putString("nightPlan", json).putLong("nightPlanAt", System.currentTimeMillis()).apply()
            try { SleepRecService.sync(act, pj) } catch (e: Exception) { NightService.err(act, "rec", e) }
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
                        setDataSource(f.absolutePath); prepare(); SleepRecService.quiet(this.duration + 3000L)
                        val g = (v * v).toFloat().coerceIn(0f, 1f); setVolume(g, g)
                        setOnCompletionListener { MediaVol.restore(act) }
                        MediaVol.max(act)
                        val lead = MediaVol.btLead(act)
                        if (lead > 0) { SleepRecService.quiet(this.duration + lead + 3000L); val mp0 = this; android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ try { mp0.start() } catch (e: Exception) { } }, lead) } else start()
                    }
                } catch (e: Exception) { NightService.err(act, "testCue", e) }
            }
            "ok"
        } catch (e: Exception) { "bad" }
    }

    // where the test sound is right now, in ms (-1 = no player yet; -2 = it finished)
    @JavascriptInterface
    fun testPos(): Int {
        val p = testPlayer ?: return -1
        return try { if (!p.isPlaying && p.currentPosition >= p.duration - 60) -2 else p.currentPosition } catch (e: Exception) { -1 }
    }

    @JavascriptInterface
    fun stopTestFile() {
        act.runOnUiThread {
            try { testPlayer?.release() } catch (e: Exception) { }
            testPlayer = null
            try { MediaVol.restore(act) } catch (e: Exception) { }
        }
    }

    // opens Security and privacy (Auto Blocker is listed there); if that fails, the Settings home screen
    @JavascriptInterface
    fun openAutoBlocker(): String {
        Reopen.grace()
        act.runOnUiThread {
            try { act.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) } catch (e: Exception) {
                try { act.startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (e2: Exception) { }
            }
        }
        return "security"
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
                    setDataSource(f.absolutePath); prepare(); SleepRecService.quiet(this.duration + 3000L)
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

    // the cue training picture: sideways, no system bars, screen stays on, media volume as for night cues
    @Suppress("DEPRECATION")
    @JavascriptInterface
    fun stage(on: Boolean) {
        act.runOnUiThread {
            try {
                if (on) {
                    act.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    MediaVol.max(act)
                } else {
                    act.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    MediaVol.restore(act)
                }
                act.window.decorView.systemUiVisibility = if (on) (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION) else 0
            } catch (e: Exception) { NightService.err(act, "stage", e) }
        }
    }

    @JavascriptInterface
    fun nightEnd() {
        SleepRecService.stop(act)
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
                "listen" -> if (Build.VERSION.SDK_INT >= 30) Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, NotifListener.comp(act).flattenToString())
                    else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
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

    // ---- sleep sound clips ----
    @JavascriptInterface
    fun recAsk() {
        Reopen.grace()
        if (Build.VERSION.SDK_INT >= 23) act.runOnUiThread {
            try {
                if (act.checkSelfPermission("android.permission.RECORD_AUDIO") != android.content.pm.PackageManager.PERMISSION_GRANTED)
                    act.requestPermissions(arrayOf("android.permission.RECORD_AUDIO"), 12)
            } catch (e: Exception) { }
        }
    }

    // [{id, t, len, peak, size}] newest first
    @JavascriptInterface
    fun recList(): String = try { SleepRecService.list(act).toString() } catch (e: Exception) { "[]" }

    // test screen: live loudness through the same detector, nothing saved
    @JavascriptInterface
    fun recTestStart(cfg: String): String = try { SleepRecService.testStart(act, cfg) } catch (e: Exception) { "error" }

    @JavascriptInterface
    fun recTestCfg(cfg: String) { SleepRecService.testCfg(cfg) }

    @JavascriptInterface
    fun recTestPoll(): String = try { SleepRecService.testPoll() } catch (e: Exception) { "{}" }

    @JavascriptInterface
    fun recTestStop() { SleepRecService.testStop() }

    // the page was touched: the recorder ignores sound for a few seconds
    @JavascriptInterface
    fun recBusy() { SleepRecService.quiet(12000L) }

    // one clip's loudness numbers (per 50 ms) for labelling
    @JavascriptInterface
    fun recFrames(id: String): String = SleepRecService.frames(act, id)

    private var clipPlayer: android.media.MediaPlayer? = null
    @JavascriptInterface
    fun recPlay(id: String): String = recPlayAt(id, 0)

    // play a clip from ms milliseconds in (the wave bar)
    @JavascriptInterface
    fun recPlayAt(id: String, ms: Int): String {
        val f = java.io.File(SleepRecService.dir(act), Store.safe(id) + ".wav")
        if (!f.exists()) return "nofile"
        act.runOnUiThread {
            try {
                clipPlayer?.release()
                clipPlayer = android.media.MediaPlayer().apply {
                    setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    setDataSource(f.absolutePath); prepare()
                    val at = ms.coerceIn(0, maxOf(0, this.duration - 50)); if (at > 0) seekTo(at)
                    SleepRecService.quiet(this.duration - at + 3000L)
                    setOnCompletionListener { mp -> try { mp.release() } catch (e: Exception) { }; if (clipPlayer === mp) clipPlayer = null }
                    start()
                }
            } catch (e: Exception) { NightService.err(act, "recPlay", e) }
        }
        return "ok"
    }

    // where the clip player is, in ms; -1 when nothing plays
    @JavascriptInterface
    fun recPos(): Int = try { val p = clipPlayer; if (p != null && p.isPlaying) p.currentPosition else -1 } catch (e: Exception) { -1 }

    @JavascriptInterface
    fun recStop() { act.runOnUiThread { try { clipPlayer?.release() } catch (e: Exception) { }; clipPlayer = null } }

    @JavascriptInterface
    fun recLock(id: String, on: Boolean) { try { SleepRecService.setLock(act, id, on) } catch (e: Exception) { } }

    @JavascriptInterface
    fun recDelete(id: String) { try { SleepRecService.delete(act, id) } catch (e: Exception) { } }

    @JavascriptInterface
    fun recDeleteAll() { try { SleepRecService.deleteAll(act) } catch (e: Exception) { } }

    private fun askNotifications() {
        if (Build.VERSION.SDK_INT >= 33) act.runOnUiThread {
            try {
                if (act.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED)
                    act.requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 11)
            } catch (e: Exception) { }
        }
    }
}
