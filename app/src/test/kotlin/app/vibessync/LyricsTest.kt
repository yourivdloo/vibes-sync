package app.vibessync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LyricsTest {
    private val lyrics = FoundLyrics(
        plain = "Eerste regel\nTwééde regel’s",
        synced = listOf(1_230L to "Eerste regel", 65_400L to "Twééde regel’s"),
    )

    @Test fun lrcTimes() {
        val l = Lrclib.parseLrc("[00:01.23] Eerste\n[01:05.4]Tweede\n[ar: iemand]\n[02:00.000][02:30.50] Refrein")
        assertEquals(listOf(1_230L, 65_400L, 120_000L, 150_500L), l.map { it.first })
        assertEquals("Refrein", l[3].second)
    }

    @Test fun writeThenDetect() {
        val f = File.createTempFile("lyr", ".mp3")
        f.writeBytes(ByteArray(2000) { 0x55 })
        Id3.write(f, "Titel", "Artiest", null, null)
        assertFalse(Id3.hasLyrics(f.readBytes()))
        val withLyrics = Id3.addLyrics(f.readBytes(), lyrics)
        assertNotNull(withLyrics)
        assertTrue(Id3.hasLyrics(withLyrics!!))
        // Audio blijft precies hetzelfde.
        assertTrue(Id3.stripTag(withLyrics).contentEquals(ByteArray(2000) { 0x55 }))
        f.delete()
    }

    private fun tagged(): File {
        val f = File.createTempFile("lyr", ".mp3")
        f.writeBytes(ByteArray(2000) { 0x55 })
        Id3.write(f, "Titel", "Artiest", null, null)
        return f
    }

    @Test fun states() {
        val f = tagged()
        val none = f.readBytes()
        assertEquals(Id3.LyricsState.NONE, Id3.lyricsState(none))
        val plainOnly = Id3.addLyrics(none, FoundLyrics("Gewoon\nTekst", emptyList()))!!
        assertEquals(Id3.LyricsState.PLAIN, Id3.lyricsState(plainOnly))
        // Alleen de getimede versie erbij: de gewone tekst blijft, er komt één SYLT bij.
        val upgraded = Id3.addLyrics(plainOnly, lyrics, onlySynced = true)!!
        assertEquals(Id3.LyricsState.SYNCED, Id3.lyricsState(upgraded))
        assertEquals(listOf("USLT", "SYLT"), Id3.lyricFramesOf(upgraded).map { it.first })
        // spotDL-stijl: LRC-tekst in USLT telt als getimed.
        val lrc = Id3.addLyrics(none, FoundLyrics("[00:01.00] Hoi\n[00:02.00] Doei", emptyList()))!!
        assertEquals(Id3.LyricsState.SYNCED, Id3.lyricsState(lrc))
        // De tag-lengte uit de eerste 10 bytes klopt met waar de audio begint.
        assertEquals(upgraded.size - 2000, Id3.tagLength(upgraded.copyOf(10)))
        f.delete()
    }

    @Test fun keepOnNewVersion() {
        val old = Id3.addLyrics(tagged().readBytes(), lyrics)!!
        val keep = Id3.lyricFramesOf(old)
        val f = tagged()
        Id3.write(f, "Titel", "Artiest", null, null, lyrics = null, keep = keep)
        val b = f.readBytes()
        assertEquals(Id3.LyricsState.SYNCED, Id3.lyricsState(b))
        assertTrue(Id3.lyricFramesOf(b).zip(keep).all { (x, y) -> x.first == y.first && x.second.contentEquals(y.second) })
        f.delete()
    }

    /** Met LYRICS_TEST_DIR: vult echte mp3's aan tot *.out.mp3, om met een andere tag-lezer na te kijken. */
    @Test fun realFiles() {
        val dir = System.getenv("LYRICS_TEST_DIR")?.let(::File) ?: return
        dir.listFiles { f -> f.name.endsWith(".mp3") && !f.name.endsWith(".out.mp3") }!!.forEach { f ->
            val out = Id3.addLyrics(f.readBytes(), lyrics)
            assertNotNull(f.name, out)
            File(dir, f.name.removeSuffix(".mp3") + ".out.mp3").writeBytes(out!!)
        }
    }
}
