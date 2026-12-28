package app.vibessync

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SourcesTest {
    private fun res(name: String) = javaClass.classLoader!!.getResource(name)!!.readText()

    @Test fun linksOfAllKinds() {
        val pl = SpLink(Kind.PLAYLIST, "37i9dQZF1DWXRqgorJj26U")
        assertEquals(pl, Spotify.parseLink("https://open.spotify.com/playlist/37i9dQZF1DWXRqgorJj26U?si=abc123"))
        assertEquals(pl, Spotify.parseLink("Kijk dit: https://open.spotify.com/intl-nl/playlist/37i9dQZF1DWXRqgorJj26U"))
        assertEquals(pl, Spotify.parseLink("spotify:playlist:37i9dQZF1DWXRqgorJj26U"))
        assertEquals(SpLink(Kind.TRACK, "0ofHAoxe9vBkTCp2UQIavz"), Spotify.parseLink("https://open.spotify.com/track/0ofHAoxe9vBkTCp2UQIavz?si=x"))
        assertEquals(SpLink(Kind.ALBUM, "1bt6q2SruMsBtcerNVtpZB"), Spotify.parseLink("https://open.spotify.com/album/1bt6q2SruMsBtcerNVtpZB"))
        assertNull(Spotify.parseLink("https://open.spotify.com/artist/08GQAI4eElDnROBrJRGE0X"))
        assertNull(Spotify.parseLink("gewoon wat tekst"))
        assertTrue(Spotify.isShortLink("https://spotify.link/AbC123xyz"))
    }

    @Test fun parsesAlbumEmbed() {
        val a = Spotify.parseEmbed(SpLink(Kind.ALBUM, "x"), res("album.html"))
        assertEquals(Kind.ALBUM, a.kind)
        assertEquals("Rumours", a.name)
        assertEquals("Fleetwood Mac", a.subtitle)
        assertEquals(11, a.tracks.size)
        assertNotNull(a.cover)
        assertEquals("Fleetwood Mac - Rumours", a.folderName)
        assertFalse(a.maybeCapped)
    }

    @Test fun parsesTrackEmbed() {
        val t = Spotify.parseEmbed(SpLink(Kind.TRACK, "x"), res("track.html"))
        assertEquals(Kind.TRACK, t.kind)
        assertEquals(1, t.tracks.size)
        assertEquals("Dreams - 2004 Remaster", t.tracks[0].title)
        assertEquals("Fleetwood Mac", t.tracks[0].artist)
        assertEquals(257800L, t.tracks[0].durationMs)
        assertTrue(t.cover!!.startsWith("https://"))
        assertEquals("Losse nummers", t.folderName)
    }

    @Test fun parsesEmbed() {
        val p = Spotify.parseEmbed(SpLink(Kind.PLAYLIST, "x"), res("embed.html"))
        assertEquals("Rock Classics", p.name)
        assertEquals(5, p.tracks.size)
        assertEquals("Dreams - 2004 Remaster", p.tracks[0].title)
        assertEquals("Fleetwood Mac", p.tracks[0].artist)
        assertEquals(257800L, p.tracks[0].durationMs)
        assertNotNull(p.cover)
    }

    @Test fun parsesYtMusic() {
        val hits = YtMusic.parse(JSONObject(res("ytm.json")))
        assertTrue(hits.size >= 5)
        val h = hits[0]
        assertEquals("pqrUQrAcfo4", h.videoId)
        assertEquals("Do I Wanna Know?", h.title)
        assertEquals("Arctic Monkeys", h.artist)
        assertEquals("AM", h.album)
        assertEquals(273_000L, h.durationMs)
        assertTrue(h.thumb!!.endsWith("=w544-h544-l90-rj"))
    }

    @Test fun matcherPicksRightSong() {
        val hits = YtMusic.parse(JSONObject(res("ytm.json")))
        val sp = SpTrack("Do I Wanna Know?", "Arctic Monkeys", 272_394, "")
        assertEquals("pqrUQrAcfo4", Matcher.best(sp, hits)!!.first.videoId)
    }

    @Test fun matcherAvoidsLiveAndRejectsJunk() {
        val sp = SpTrack("Dreams - 2004 Remaster", "Fleetwood Mac", 257_800, "")
        val live = YtHit("a", "Dreams (Live)", "Fleetwood Mac", null, 260_000, null)
        val studio = YtHit("b", "Dreams", "Fleetwood Mac", "Rumours", 257_000, null)
        assertEquals("b", Matcher.best(sp, listOf(live, studio))!!.first.videoId)
        val other = YtHit("c", "Something Else", "Other Band", null, 100_000, null)
        assertNull(Matcher.best(sp, listOf(other)))
        assertEquals("Fleetwood Mac Dreams", Matcher.query(sp))
    }

    @Test fun durations() {
        assertEquals(273_000L, YtMusic.parseDuration("4:33"))
        assertEquals(3_723_000L, YtMusic.parseDuration("1:02:03"))
        assertEquals(0L, YtMusic.parseDuration("787M plays"))
    }

    @Test fun id3RoundTrip() {
        val f = File.createTempFile("id3test", ".mp3")
        val audio = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 1, 2, 3, 4)
        // Bestaande tag die vervangen moet worden.
        f.writeBytes(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0, 0, 0, 0, 3, 9, 9, 9) + audio)
        Id3.write(f, "Ça plane pour moi", "Plastic Bertrand", "AN1", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1))
        val b = f.readBytes()
        assertEquals('I'.code.toByte(), b[0])
        assertEquals(3.toByte(), b[3])
        assertArrayEquals(audio, Id3.stripTag(b))
        val s = String(b, Charsets.ISO_8859_1)
        assertTrue(s.contains("TIT2") && s.contains("TPE1") && s.contains("TALB") && s.contains("APIC"))
        f.delete()
    }

    @Test fun safeNames() {
        assertEquals("ACDC - Back In Black", Sync.safe("AC/DC - Back In Black"))
        assertEquals("What - Why", Sync.safe("What? - Why*"))
    }
}
