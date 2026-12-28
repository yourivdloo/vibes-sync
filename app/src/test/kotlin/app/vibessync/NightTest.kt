package app.vibessync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.Calendar

class NightTest {
    private fun at(day: Int, hour: Int, minute: Int = 0) = Calendar.getInstance().apply {
        clear()
        set(2026, Calendar.DECEMBER, day, hour, minute)
    }.timeInMillis

    @Test fun eveningGoesToTonight() {
        // 's Avonds aangezet: de eerste ronde is vannacht om 3:00, niet pas een dag later.
        assertEquals(at(3, 3), nextNight(at(2, 22), 3))
    }

    @Test fun earlyNightStaysTonight() {
        assertEquals(at(3, 3), nextNight(at(3, 1, 30), 3))
    }

    @Test fun afterARunGoesToTomorrow() {
        assertEquals(at(4, 3), nextNight(at(3, 3, 5), 3))
        assertEquals(at(4, 3), nextNight(at(3, 3), 3))
    }

    @Test fun missedNightIsInThePast() {
        // Laatste ronde gisteren 3:05; vannacht gemist en nu is het 9:00: de geplande tijd ligt al
        // achter ons, dus WorkManager haalt hem in zodra wifi en lader er zijn.
        val next = nextNight(at(2, 3, 5), 3)
        assertEquals(at(3, 3), next)
        assertTrue(next < at(3, 9))
    }

    @Test fun privatePlaylistPageIsRecognised() {
        // Zo ziet Spotify's embed-pagina eruit voor een privé of verwijderde playlist.
        val html = """<script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":{"status":404,"title":"Page not found"}}}</script>"""
        val e = runCatching { Spotify.parseEmbed(SpLink(Kind.PLAYLIST, "x"), html) }.exceptionOrNull()
        assertTrue(e is NotPublic)
        assertFalse(e!!.message!!.contains("HTTP"))
    }
}
