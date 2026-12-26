package com.fatherman.lucidalarms

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import android.webkit.JavascriptInterface
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Where a backup is put together and unpacked. Not part of Android's own cloud backup.
object Backup {
    const val SAVE = 4201
    const val OPEN = 4202

    private fun root(c: Context) = File(c.noBackupFilesDir, "backup").apply { mkdirs() }
    fun outDir(c: Context) = File(root(c), "out")
    fun inDir(c: Context) = File(root(c), "in")
    fun undo(c: Context) = File(root(c), "undo.zip")
    fun marker(c: Context) = File(root(c), "apply")

    // a restore was started and has not finished: it must be finished before the app is used
    fun pending(c: Context) = marker(c).exists() && File(inDir(c), "page.json").exists()

    fun write(c: Context, out: java.io.OutputStream) =
        BackupFile.write(out, outDir(c), SleepRecService.dir(c), System.currentTimeMillis(), BuildConfig.VERSION_CODE)

    fun keepUndo(c: Context) {
        val tmp = File(root(c), "undo.tmp")
        FileOutputStream(tmp).use { write(c, it) }
        check(tmp.renameTo(undo(c)))
    }

    // the clip folder becomes what the backup holds; safe to run again if it was cut short
    fun putClips(c: Context) {
        val target = SleepRecService.dir(c)
        val fresh = File(target.parentFile, "clips.new")
        fresh.deleteRecursively()
        check(fresh.mkdirs())
        // (copies get today's date, so the 10-day clean-up does not remove restored clips at once)
        File(inDir(c), "clips").listFiles()?.forEach { it.copyTo(File(fresh, it.name), true) }
        check(target.deleteRecursively())
        check(fresh.renameTo(target))
    }

    fun save(c: Context, uri: Uri): Boolean = try {
        c.contentResolver.openOutputStream(uri, "wt")!!.use { write(c, it) }
        true
    } catch (e: Exception) {
        try { DocumentsContract.deleteDocument(c.contentResolver, uri) } catch (x: Exception) { }
        false
    }

    fun open(c: Context, uri: Uri?): JSONObject = try {
        marker(c).delete()   // a newly unpacked file is never applied without being confirmed
        val input = if (uri == null) undo(c).inputStream() else c.contentResolver.openInputStream(uri)!!
        val list = input.use { BackupFile.read(it, inDir(c)) }
        JSONObject().put("ok", true).put("made", list.getLong("made")).put("undo", uri == null)
    } catch (e: Exception) { JSONObject().put("ok", false) }

    fun fileName() = "Lucid Alarms backup " + SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.US).format(Date()) + ".zip"
}

// The page calls these as window.LucidBackup.*; long jobs answer through window.lucidBk(what, result).
class BackupBridge(private val act: MainActivity) {
    private fun busyNow() = NightService.running || AlarmService.ringing || SleepRecService.running

    private fun job(what: String, work: () -> JSONObject) {
        Thread {
            val r = try { work() } catch (e: Throwable) { JSONObject().put("ok", false) }
            act.tell(what, r)
        }.start()
    }

    @JavascriptInterface
    fun state(): String = JSONObject().put("busy", busyNow()).put("undo", Backup.undo(act).exists())
        .put("pending", if (Backup.pending(act)) Backup.marker(act).readText() else "").toString()

    @JavascriptInterface
    fun begin() { Backup.outDir(act).deleteRecursively(); File(Backup.outDir(act), "blobs").mkdirs() }

    @JavascriptInterface
    fun blob(n: Int, b64: String): Boolean = try {
        FileOutputStream(File(Backup.outDir(act), "blobs/$n"), true).use { it.write(Base64.decode(b64, Base64.DEFAULT)) }
        true
    } catch (e: Exception) { false }

    @JavascriptInterface
    fun page(json: String): Boolean = try { File(Backup.outDir(act), "page.json").writeText(json); true } catch (e: Exception) { false }

    @JavascriptInterface
    fun save() = act.pickFile(
        Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip")
            .putExtra(Intent.EXTRA_TITLE, Backup.fileName()), Backup.SAVE
    )

    @JavascriptInterface
    fun pick() = act.pickFile(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), Backup.OPEN)

    @JavascriptInterface
    fun pickUndo() = job("picked") { Backup.open(act, null) }

    @JavascriptInterface
    fun keepUndo() = job("kept") { Backup.keepUndo(act); JSONObject().put("ok", true) }

    // from here on the restore page does the work, with the app's own page closed
    @JavascriptInterface
    fun apply(kind: String): Boolean {
        if (busyNow() || !File(Backup.inDir(act), "page.json").exists()) return false
        Backup.marker(act).writeText(if (kind == "undo") "undo" else "restore")
        act.openRestore()
        return true
    }

    @JavascriptInterface
    fun text(): String = File(Backup.inDir(act), "page.json").readText()

    @JavascriptInterface
    fun size(n: Int): Double = File(Backup.inDir(act), "blobs/$n").length().toDouble()

    @JavascriptInterface
    fun read(n: Int, at: Double, len: Int): String {
        RandomAccessFile(File(Backup.inDir(act), "blobs/$n"), "r").use { f ->
            f.seek(at.toLong())
            val b = ByteArray(minOf(len.toLong(), f.length() - at.toLong()).toInt())
            f.readFully(b)
            return Base64.encodeToString(b, Base64.NO_WRAP)
        }
    }

    @JavascriptInterface
    fun clips(): Boolean = try { Backup.putClips(act); true } catch (e: Exception) { false }

    // the restore failed part way: put back what was there before
    @JavascriptInterface
    fun rollback(): Boolean {
        if (!Backup.undo(act).exists() || !Backup.open(act, null).optBoolean("ok")) return false
        Backup.marker(act).writeText("rollback")
        return true
    }

    @JavascriptInterface
    fun finish() {
        val kind = try { Backup.marker(act).readText() } catch (e: Exception) { "" }
        Backup.marker(act).delete()
        // after an undo (or a roll back) the app is back to what the undo file holds
        if (kind == "undo" || kind == "rollback") Backup.undo(act).delete()
        // alarms and day cues that the old settings had planned; the page plans its own again
        try { DayCue.set(act, "{}") } catch (e: Exception) { }
        Backup.inDir(act).deleteRecursively()
        Backup.outDir(act).deleteRecursively()
        act.restoreDone()
    }
}
