package com.fatherman.lucidalarms

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager

// While the lock is on (Start all alarms until the dream notes screen is closed), the app reopens itself
// every few seconds when you leave it. Never during a ringing alarm, a phone call, a locked or dark screen,
// or for 3 minutes after the app itself opened another screen (settings, a link, a file picker).
object Reopen {
    private val h = Handler(Looper.getMainLooper())
    private var r: Runnable? = null
    @Volatile private var visible = true
    @Volatile var graceUntil = 0L

    fun grace() { graceUntil = System.currentTimeMillis() + 180_000L }

    fun shown() { visible = true; stop() }

    fun stop() { r?.let { h.removeCallbacks(it) }; r = null }

    fun hidden(c: Context) {
        visible = false
        stop()
        val p = Store.prefs(c)
        if (!p.getBoolean("lockOn", false)) return
        val app = c.applicationContext
        val run = object : Runnable {
            override fun run() {
                if (visible) return
                val pp = Store.prefs(app)
                if (!pp.getBoolean("lockOn", false)) { r = null; return }
                if (canPop(app)) try {
                    app.startActivity(Intent(app, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                } catch (e: Exception) { }
                h.postDelayed(this, sec(app) * 1000L)
            }
        }
        r = run
        h.postDelayed(run, sec(app) * 1000L)
    }

    private fun sec(c: Context) = Store.prefs(c).getInt("lockSec", 50).coerceIn(1, 180)

    private fun canPop(c: Context): Boolean {
        if (System.currentTimeMillis() < graceUntil) return false
        if (AlarmService.ringing) return false
        try {
            val pm = c.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isInteractive) return false
            val km = c.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (km.isKeyguardLocked) return false
            val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val m = am.mode
            if (m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_IN_COMMUNICATION || m == AudioManager.MODE_RINGTONE) return false
        } catch (e: Exception) { }
        return true
    }
}
