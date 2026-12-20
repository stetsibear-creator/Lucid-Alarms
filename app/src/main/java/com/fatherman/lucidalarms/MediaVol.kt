package com.fatherman.lucidalarms

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper

// Cues play at the set cue volume no matter where the phone's media volume is:
// media volume goes to max while a cue plays, then the old volume comes back.
// With Bluetooth or wired headphones the media volume is left alone (max in earbuds is far too loud):
// the cue % is then a share of the volume set on the phone for those headphones.
object MediaVol {
    // where media sound goes now (Android 13+: the real route; older: any connected output)
    private fun outTypes(c: Context): List<Int> = try {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= 33)
            am.getAudioDevicesForAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()).map { it.type }
        else am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
    } catch (e: Exception) { emptyList() }
    // 8 A2DP, 23 hearing aid, 26 LE headset, 27 LE speaker, 30 LE broadcast
    private val BT = setOf(8, 23, 26, 27, 30)
    // 3 wired headset, 4 wired headphones, 22 USB headset
    private val WIRED = setOf(3, 4, 22)
    fun bluetooth(c: Context): Boolean = outTypes(c).any { it in BT }
    fun headphones(c: Context): Boolean = outTypes(c).any { it in BT || it in WIRED }

    // Bluetooth devices often cut off the start of a short sound after a quiet spell:
    // play 1.5 s of silence now and start the real sound after the returned ms (0 = no Bluetooth)
    fun btLead(c: Context): Long {
        if (!bluetooth(c)) return 0L
        return try {
            val sr = 22050; val n = sr * 3 / 2
            val t = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(sr).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(n * 2).build()
            t.write(ShortArray(n), 0, n); t.play()
            Handler(Looper.getMainLooper()).postDelayed({ try { t.release() } catch (e: Exception) { } }, 3000L)
            1000L
        } catch (e: Exception) { 0L }
    }

    fun max(c: Context) {
        if (headphones(c)) return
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
