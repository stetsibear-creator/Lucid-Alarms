package com.fatherman.lucidalarms

import android.content.Context
import android.media.AudioManager

// Cues play at the set cue volume no matter where the phone's media volume is:
// media volume goes to max while a cue plays, then the old volume comes back.
object MediaVol {
    fun max(c: Context) {
        try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val p = Store.prefs(c)
            if (p.getInt("savedMusic", -1) < 0) p.edit().putInt("savedMusic", am.getStreamVolume(AudioManager.STREAM_MUSIC)).apply()
            am.setStreamVolume(AudioManager.STREAM_MUSIC, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0)
        } catch (e: Exception) { }
    }

    fun restore(c: Context) {
        try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val p = Store.prefs(c)
            val v = p.getInt("savedMusic", -1)
            if (v >= 0) { am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0); p.edit().putInt("savedMusic", -1).apply() }
        } catch (e: Exception) { }
    }
}
