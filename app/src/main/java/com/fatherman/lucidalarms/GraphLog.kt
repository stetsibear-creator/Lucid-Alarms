package com.fatherman.lucidalarms

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// One number a minute for the Sleep graph: the biggest phone movement, and the loudest sound
// (sound only while Sleep sounds is listening). The page takes a night's numbers when the session ends.
object GraphLog {
    private var mMin = 0L
    private var mMax = 0.0
    private var sMin = 0L
    private var sMax = -100.0

    private fun file(c: Context) = File(Store.dir(c).parentFile, "graph.csv")

    private fun line(c: Context, min: Long, kind: String, v: Long) {
        try { file(c).appendText("$min,$kind,$v\n") } catch (e: Exception) { }
    }

    // movement is kept in thousandths of m/s2
    @Synchronized fun move(c: Context, d: Double) {
        val min = System.currentTimeMillis() / 60000L
        if (min != mMin) { if (mMin > 0) line(c, mMin, "m", Math.round(mMax * 1000)); mMin = min; mMax = 0.0 }
        if (d > mMax) mMax = d
    }

    @Synchronized fun sound(c: Context, db: Double) {
        val min = System.currentTimeMillis() / 60000L
        if (min != sMin) { if (sMin > 0) line(c, sMin, "s", Math.round(sMax)); sMin = min; sMax = -100.0 }
        if (db > sMax) sMax = db
    }

    // {m:[[minute,value]], s:[[minute,value]]} between two times; lines older than 3 days are dropped
    @Synchronized fun take(c: Context, from: Long, to: Long): String {
        if (mMin > 0) { line(c, mMin, "m", Math.round(mMax * 1000)); mMin = 0L; mMax = 0.0 }
        if (sMin > 0) { line(c, sMin, "s", Math.round(sMax)); sMin = 0L; sMax = -100.0 }
        val m = JSONArray(); val s = JSONArray()
        try {
            val f = file(c)
            if (f.exists()) {
                val old = System.currentTimeMillis() / 60000L - 3 * 24 * 60
                val keep = StringBuilder()
                f.readLines().forEach { l ->
                    val p = l.split(',')
                    val min = p.getOrNull(0)?.toLongOrNull() ?: return@forEach
                    val v = p.getOrNull(2)?.toLongOrNull() ?: return@forEach
                    if (min < old) return@forEach
                    keep.append(l).append('\n')
                    if (min >= from / 60000L && min <= to / 60000L) (if (p[1] == "m") m else s).put(JSONArray().put(min).put(v))
                }
                f.writeText(keep.toString())
            }
        } catch (e: Exception) { }
        return JSONObject().put("m", m).put("s", s).toString()
    }
}
