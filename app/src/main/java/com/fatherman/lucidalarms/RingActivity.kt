package com.fatherman.lucidalarms

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import java.text.DateFormat
import java.util.Date

// Full-screen alarm shown over the lock screen.
class RingActivity : Activity() {
    private val tickH = Handler(Looper.getMainLooper())
    private var ticker: Runnable? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        else @Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        AlarmService.ringScreen = WeakReference(this)
        if (!AlarmService.ringing) { finish(); return }
        val wbtb = AlarmService.curKind == "wbtb"
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0F1B3D"))
            setPadding(60, 60, 60, 60)
        }
        val moon = TextView(this).apply { text = "☾"; textSize = 72f; setTextColor(Color.parseColor("#F4E7B0")); gravity = Gravity.CENTER }
        val time = TextView(this).apply {
            text = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
            textSize = 56f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        }
        val recall = AlarmService.curRecall
        val title = when (AlarmService.curKind) { "wbtb" -> if (recall) "Dream recall alarm" else "WBTB alarm"; "deild" -> "DEILD alarm"; else -> "Lucid Alarms" }
        val msg = when (AlarmService.curKind) {
            "wbtb" -> if (recall) "Tap the button and write your dream." else "Time to wake up. Tap the button when you are awake."
            "deild" -> "Stay still. Go back to sleep."
            else -> "Test alarm"
        }
        val label = TextView(this).apply { text = title; textSize = 20f; setTextColor(Color.parseColor("#C9D0F0")); gravity = Gravity.CENTER; setPadding(0, 10, 0, 10) }
        val note = TextView(this).apply { text = msg; textSize = 17f; setTextColor(Color.parseColor("#C9D0F0")); gravity = Gravity.CENTER; setPadding(0, 0, 0, 80) }
        val stop = Button(this).apply {
            text = if (wbtb) (if (recall) "I'm awake" else "I'm awake and ready") else "Stop"; textSize = 24f; setTextColor(Color.parseColor("#0F1B3D")); isAllCaps = false
            background = GradientDrawable().apply { cornerRadius = 60f; setColor(Color.parseColor("#8A94FF")) }
            setPadding(0, 40, 0, 40)
            setOnClickListener { if (wbtb) turnOff() else { stopRing(null); finish() } }
        }
        col.addView(moon); col.addView(time); col.addView(label)
        if (wbtb) {
            // how long it has been ringing, and how much of that was the slow rise
            val rt = TextView(this).apply { textSize = 20f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(0, 6, 0, 0) }
            val rr = TextView(this).apply { textSize = 12f; setTextColor(Color.parseColor("#9AA3D6")); gravity = Gravity.CENTER; setPadding(0, 2, 0, 14) }
            col.addView(rt); col.addView(rr)
            fun m(ms: Long): String { val s = ms / 1000; return (s / 60).toString() + ":" + (s % 60).toString().padStart(2, '0') }
            val tick = object : Runnable {
                override fun run() {
                    val st = AlarmService.ringStats()
                    rt.text = "Ringing for " + m(st[0])
                    rr.text = if (AlarmService.riseSec > 0) m(st[1]) + " of that was the slow rise (still getting louder)" else "No slow rise: full volume from the start"
                    tickH.postDelayed(this, 1000)
                }
            }
            ticker = tick; tickH.post(tick)
        }
        col.addView(note)
        col.addView(stop, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        setContentView(col)
    }

    private fun stopRing(how: String?) {
        val i = Intent(this, AlarmService::class.java).setAction(AlarmService.ACTION_STOP)
        if (how != null) i.putExtra("how", how)
        startService(i)
    }

    // WBTB: stop the sound now, then open the app (after unlocking) so the awake screen shows
    private fun turnOff() {
        if (AlarmService.ringScreen?.get() === this) AlarmService.ringScreen = null
        stopRing("turnoff")
        val km = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        if (Build.VERSION.SDK_INT >= 26 && km.isKeyguardLocked) {
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() { openApp() }
                override fun onDismissCancelled() { finish() }
                override fun onDismissError() { finish() }
            })
        } else openApp()
    }

    private fun openApp() {
        try { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { }
        finish()
    }

    override fun onDestroy() {
        ticker?.let { tickH.removeCallbacks(it) }
        if (AlarmService.ringScreen?.get() === this) AlarmService.ringScreen = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { /* back does not dismiss a ringing alarm */ }
}
