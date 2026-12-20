package com.fatherman.lucidalarms

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper

// Test loadout only: a short beep right before every cue and alarm, even when movement silenced the sound
object Beep {
    fun on(c: Context): Boolean = NightService.plan(c).optBoolean("test", false)
    fun play() {
        SleepRecService.quiet(1500)
        try {
            val tg = ToneGenerator(AudioManager.STREAM_ALARM, 90)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 250)
            Handler(Looper.getMainLooper()).postDelayed({ try { tg.release() } catch (e: Exception) { } }, 700)
        } catch (e: Exception) { }
    }
}
