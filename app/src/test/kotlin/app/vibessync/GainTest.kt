package app.vibessync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GainTest {
    private val audio = ByteArray(2000) { (it * 7).toByte() }.also { it[0] = 0xFF.toByte(); it[1] = 0xFB.toByte() }

    @Test fun addToFileWithoutTag() {
        val out = Id3.addGain(audio, Gain.tagValue(-9.0))!!
        assertTrue(Id3.hasGain(out))
        assertArrayEquals(audio, Id3.stripTag(out))
    }

    @Test fun keepsOtherFrames() {
        val f = kotlin.io.path.createTempFile(suffix = ".mp3").toFile()
        f.writeBytes(audio)
        Id3.write(f, "Titel", "Artiest", null, null, FoundLyrics("la la", emptyList()))
        val tagged = f.readBytes()
        assertFalse(Id3.hasGain(tagged))
        val out = Id3.addGain(tagged, Gain.tagValue(-14.0))!!
        assertTrue(Id3.hasGain(out))
        assertEquals(Id3.LyricsState.PLAIN, Id3.lyricsState(out))
        assertArrayEquals(audio, Id3.stripTag(out))
        f.delete()
    }

    @Test fun writtenAtDownload() {
        val f = kotlin.io.path.createTempFile(suffix = ".mp3").toFile()
        f.writeBytes(audio)
        Id3.write(f, "Titel", "Artiest", null, null, gain = Gain.tagValue(-7.5))
        assertNotNull(f.readBytes().takeIf { Id3.hasGain(it) })
        f.delete()
    }

    @Test fun value() = assertEquals("-9.00 dB", Gain.tagValue(-9.0))
}
