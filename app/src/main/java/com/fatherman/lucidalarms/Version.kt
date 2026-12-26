package com.fatherman.lucidalarms

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

// The newest released build, asked from GitHub each time the app is opened. The last answer is kept for when there is no internet.
object Version {
    private const val LATEST = "https://api.github.com/repos/stetsibear-creator/Lucid-Alarms/releases/latest"

    /** The newest app file itself, its version in its name, so the phone's browser downloads it. */
    fun download(build: Int) = "https://github.com/stetsibear-creator/Lucid-Alarms/releases/download/latest/LucidAlarms-v${build / 10}.${build % 10}.apk"

    fun old(c: Context): Boolean = BuildConfig.VERSION_CODE > 1 && prefs(c).getInt("latest", 0) > BuildConfig.VERSION_CODE

    fun newest(c: Context) = prefs(c).getInt("latest", 0)

    fun text(build: Int) = "v ${build / 10}.${build % 10}"

    fun buildOf(releaseName: String): Int =
        Regex("- build (\\d+)\\s*$").find(releaseName)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    fun label(installed: Int, latest: Int): String =
        if (installed > 1 && latest > installed) "${text(installed)} / ${text(latest)} (Old version)" else text(installed)

    private fun prefs(c: Context) = c.getSharedPreferences("lucidver", Context.MODE_PRIVATE)

    fun current(c: Context): String = label(BuildConfig.VERSION_CODE, prefs(c).getInt("latest", 0))

    fun check(c: Context, done: () -> Unit) {
        if (BuildConfig.VERSION_CODE <= 1) return
        val app = c.applicationContext
        Thread {
            try {
                val h = URL(LATEST).openConnection() as HttpURLConnection
                h.connectTimeout = 8000; h.readTimeout = 8000
                h.setRequestProperty("Accept", "application/vnd.github+json")
                h.setRequestProperty("User-Agent", "LucidAlarms")
                try {
                    if (h.responseCode == 200) {
                        val n = buildOf(JSONObject(h.inputStream.bufferedReader().readText()).optString("name"))
                        if (n > 0) { prefs(app).edit().putInt("latest", n).apply(); done() }
                    }
                } finally { h.disconnect() }
            } catch (e: Exception) { }
        }.start()
    }
}
