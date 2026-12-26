package com.fatherman.lucidalarms

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.io.path.createTempDirectory

class BackupTest {
    @Test fun label() {
        assertEquals(113, Version.buildOf("Lucid Alarms - build 113"))
        assertEquals("v 11.3", Version.label(113, 0))
        assertEquals("v 11.3", Version.label(113, 113))
        assertEquals("v 11.5", Version.label(115, 113))
        assertEquals("v 11.3 / v 11.5 (Old version)", Version.label(113, 115))
        assertEquals("v 0.1", Version.label(1, 115))
    }

    @Test fun roundTripAndBadFiles() {
        val dir = createTempDirectory().toFile()
        val stage = File(dir, "out"); File(stage, "blobs").mkdirs()
        val clips = File(dir, "clips").apply { mkdirs() }
        File(stage, "page.json").writeText("{\"ls\":{\"deild3\":\"{}\"},\"audio\":[{\"id\":\"u_1\",\"data\":{\"\$bin\":0,\"\$type\":\"ArrayBuffer\"}}],\"cues\":[]}")
        val sound = ByteArray(200000) { (it * 7).toByte() }
        File(stage, "blobs/0").writeBytes(sound)
        File(clips, "123.wav").writeBytes(sound)
        File(clips, "123.lock").writeText("1")
        File(clips, "124.wav.part").writeText("half")
        val bytes = ByteArrayOutputStream().also { BackupFile.write(it, stage, clips, 5000L, 114) }.toByteArray()

        val back = File(dir, "in")
        assertEquals(5000L, BackupFile.read(bytes.inputStream(), back).getLong("made"))
        assertArrayEquals(sound, File(back, "blobs/0").readBytes())
        assertArrayEquals(sound, File(back, "clips/123.wav").readBytes())
        assertTrue(File(back, "clips/123.lock").exists())
        assertFalse(File(back, "clips/124.wav.part").exists())

        for (bad in listOf(ByteArray(0), "hello".toByteArray(), bytes.copyOf(bytes.size / 2), bytes.copyOf().also { it[bytes.size / 2] = (it[bytes.size / 2] + 1).toByte() })) {
            assertTrue(runCatching { BackupFile.read(bad.inputStream(), back) }.isFailure)
            assertFalse(back.exists())
        }
    }
}
