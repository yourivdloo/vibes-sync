package app.vibessync

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ListenTest {
    /** 100 stukjes zoals YouTube ze geeft; [hot] zijn de seconden die vaak opnieuw beluisterd worden. */
    private fun heat(durSec: Double, hot: (Double) -> Double): List<Snippet.Heat> {
        val step = durSec / 100
        return (0 until 100).map { i -> Snippet.Heat(i * step, (i + 1) * step, hot(i * step)) }
    }

    @Test fun skipsTheStartEvenIfEveryoneStartsThere() {
        // Begin het drukst (iedereen begint daar), refrein rond 1:10.
        val h = heat(200.0) { s -> if (s < 3) 1.0 else if (s in 70.0..90.0) 0.8 else 0.2 }
        val start = Snippet.startMs(h, 200_000)
        assertEquals(70.0, start / 1000.0, 2.0)
    }

    @Test fun withoutDataStartsAtAThird() {
        assertEquals(60_000L, Snippet.startMs(emptyList(), 180_000))
    }

    @Test fun shortTrackStartsAtTheBeginning() {
        assertEquals(0L, Snippet.startMs(emptyList(), 25_000))
        assertEquals(0L, Snippet.startMs(emptyList(), 0))
    }

    @Test fun fragmentAlwaysFitsBeforeTheEnd() {
        val h = heat(120.0) { s -> if (s > 110) 1.0 else 0.1 }
        val start = Snippet.startMs(h, 120_000)
        assert(start + Snippet.LENGTH_MS <= 120_000) { "start $start" }
    }

    @Test fun readsYtDlpJson() {
        val json = JSONObject()
            .put("url", "https://rr1.googlevideo.com/videoplayback?x=1")
            .put("duration", 200)
            .put("http_headers", JSONObject().put("User-Agent", "Mozilla/5.0"))
            .put("heatmap", JSONArray(heat(200.0) { s -> if (s in 100.0..120.0) 1.0 else 0.1 }.map {
                JSONObject().put("start_time", it.startSec).put("end_time", it.endSec).put("value", it.value)
            }))
            .toString()
        val (url, headers, start) = parseStream(json)
        assertEquals("https://rr1.googlevideo.com/videoplayback?x=1", url)
        assertEquals("Mozilla/5.0", headers["User-Agent"])
        assertEquals(100.0, start / 1000.0, 2.0)
    }
}
