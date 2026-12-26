package com.fatherman.lucidalarms

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

// The one backup file: a zip with a list of its parts first, then the page's data, its sound files and the sleep sound clips.
object BackupFile {
    private const val APP = "com.fatherman.lucidalarms"
    private const val LIST = "manifest.json"
    private const val MOST = 2L * 1024 * 1024 * 1024
    private val NAME = Regex("page\\.json|blobs/[0-9]{1,6}|clips/[A-Za-z0-9_]{1,64}\\.(wav|json|lock)")

    // stage holds page.json and blobs/; clips is the clip folder
    fun write(out: OutputStream, stage: File, clips: File, made: Long, build: Int) {
        val parts = LinkedHashMap<String, File>()
        val page = File(stage, "page.json")
        require(page.isFile) { "no data" }
        parts["page.json"] = page
        File(stage, "blobs").listFiles()?.sortedBy { it.name }?.forEach { parts["blobs/" + it.name] = it }
        clips.listFiles()?.sortedBy { it.name }?.forEach { if (it.isFile && NAME.matches("clips/" + it.name)) parts["clips/" + it.name] = it }
        val sizes = JSONObject()
        parts.forEach { (n, f) -> sizes.put(n, f.length()) }
        val list = JSONObject().put("app", APP).put("format", 1).put("made", made).put("build", build).put("files", sizes)
        val z = ZipOutputStream(out)
        z.setLevel(Deflater.BEST_SPEED)
        z.putNextEntry(ZipEntry(LIST)); z.write(list.toString().toByteArray()); z.closeEntry()
        parts.forEach { (n, f) -> z.putNextEntry(ZipEntry(n)); f.inputStream().use { it.copyTo(z) }; z.closeEntry() }
        z.finish()
        z.flush()
    }

    // Unpacks into stage and checks everything. Throws (and leaves stage empty) if the file is not a whole backup of this app.
    fun read(input: InputStream, stage: File): JSONObject {
        stage.deleteRecursively()
        stage.mkdirs()
        try {
            val z = ZipInputStream(input)
            val first = z.nextEntry ?: error("not a backup")
            require(first.name == LIST) { "not a backup" }
            val head = java.io.ByteArrayOutputStream()
            val buf = ByteArray(65536)
            while (true) { val n = z.read(buf); if (n < 0) break; head.write(buf, 0, n); require(head.size() < 4_000_000) { "not a backup" } }
            val list = JSONObject(head.toString("UTF-8"))
            require(list.optString("app") == APP && list.optInt("format") == 1) { "not a backup" }
            val sizes = list.getJSONObject("files")
            var total = 0L
            sizes.keys().forEach { total += sizes.getLong(it) }
            require(total in 0..MOST) { "too big" }
            val seen = HashSet<String>()
            while (true) {
                val e = z.nextEntry ?: break
                require(NAME.matches(e.name) && sizes.has(e.name) && seen.add(e.name)) { "bad part" }
                val f = File(stage, e.name)
                f.parentFile?.mkdirs()
                val want = sizes.getLong(e.name)
                var got = 0L
                FileOutputStream(f).use { o ->
                    while (true) { val n = z.read(buf); if (n < 0) break; got += n; require(got <= want) { "bad size" }; o.write(buf, 0, n) }
                }
                require(got == want) { "bad size" }
            }
            require(seen.size == sizes.length() && seen.contains("page.json")) { "part missing" }
            val page = JSONObject(File(stage, "page.json").readText())
            page.getJSONObject("ls")
            checkBins(page.getJSONArray("audio"), stage)
            checkBins(page.getJSONArray("cues"), stage)
            return list
        } catch (e: Throwable) {
            stage.deleteRecursively()
            throw e
        }
    }

    private fun checkBins(v: Any?, stage: File) {
        if (v is JSONArray) for (i in 0 until v.length()) checkBins(v.opt(i), stage)
        if (v is JSONObject) {
            if (v.has("\$bin")) require(File(stage, "blobs/" + v.getInt("\$bin")).isFile) { "part missing" }
            else v.keys().forEach { checkBins(v.opt(it), stage) }
        }
    }
}
