package app.vibessync

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import org.json.JSONArray
import org.json.JSONObject

/** Kiest welk stuk van een nummer je te horen krijgt bij het voorbeluisteren. */
object Snippet {
    const val LENGTH_MS = 20_000L

    /** Eén stukje van YouTube's "meest herhaald"-grafiek: hoe vaak dit deel opnieuw beluisterd wordt (0..1). */
    data class Heat(val startSec: Double, val endSec: Double, val value: Double)

    fun parseHeat(arr: JSONArray?): List<Heat> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Heat(o.optDouble("start_time"), o.optDouble("end_time"), o.optDouble("value"))
        }.filter { !it.startSec.isNaN() && !it.value.isNaN() }
    }

    /**
     * Waar het fragment begint, in ms. Het drukste stuk van 20 seconden volgens YouTube, maar pas na
     * het intro: het begin scoort altijd hoog omdat iedereen daar start. Zonder gegevens: op een derde.
     */
    fun startMs(heat: List<Heat>, durationMs: Long): Long {
        if (durationMs <= LENGTH_MS + 10_000) return 0
        val dur = durationMs / 1000.0
        val win = LENGTH_MS / 1000.0
        val from = maxOf(15.0, dur * 0.1)
        val to = dur - win - 5
        val candidates = heat.filter { it.startSec in from..to }
        if (candidates.isEmpty()) return (durationMs / 3).coerceAtMost(durationMs - LENGTH_MS)
        val best = candidates.maxBy { c ->
            heat.filter { it.startSec >= c.startSec && it.startSec < c.startSec + win }.sumOf { it.value }
        }
        return (best.startSec * 1000).toLong()
    }
}

/**
 * Wat er nu voorbeluisterd wordt. key: "yt:<videoId>", "file:<docId>" of "track:<spotify-uri>".
 * [also]: wat het eigenlijk is ("yt:…" of "file:…") bij een nummer uit de lijst, zodat dezelfde
 * versie in "Andere versie" ook als spelend te zien (en te stoppen) is.
 */
data class Listen(val key: String, val loading: Boolean = true, val also: Set<String> = emptySet()) {
    fun plays(k: String) = key == k || k in also
}

/** Een geluidsbron om af te spelen: een streamlink van YouTube of een bestand in de map. */
data class Source(val uri: Uri, val headers: Map<String, String>, val startMs: Long)

/** Haalt de streamlink en de "meest herhaald"-gegevens van een YouTube-video uit de JSON van yt-dlp (-J). */
fun parseStream(json: String): Triple<String, Map<String, String>, Long> {
    val o = JSONObject(json)
    val url = o.optString("url").ifEmpty { error("geen streamlink gevonden") }
    val headers = HashMap<String, String>()
    o.optJSONObject("http_headers")?.let { h -> h.keys().forEach { k -> headers[k] = h.getString(k) } }
    val durationMs = (o.optDouble("duration", 0.0) * 1000).toLong()
    return Triple(url, headers, Snippet.startMs(Snippet.parseHeat(o.optJSONArray("heatmap")), durationMs))
}

/** Speelt een fragment af. Alleen vanaf de hoofdthread aanroepen. */
class SnippetPlayer(private val ctx: Context) {
    private var player: ExoPlayer? = null

    fun play(src: Source, onReady: () -> Unit, onEnd: () -> Unit, onError: (String) -> Unit) {
        stop()
        val http = DefaultHttpDataSource.Factory().setDefaultRequestProperties(src.headers)
        val p = ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(ctx, http)))
            .build()
        // Muziek die al speelt (bijvoorbeeld Vibes MP3) pauzeert even.
        p.setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
            true,
        )
        p.addListener(object : Player.Listener {
            private var started = false
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && !started) { started = true; onReady() }
                if (state == Player.STATE_ENDED) onEnd()
            }
            override fun onPlayerError(error: PlaybackException) = onError(error.errorCodeName)
        })
        p.setMediaItem(
            MediaItem.Builder().setUri(src.uri)
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(src.startMs)
                        .setEndPositionMs(src.startMs + Snippet.LENGTH_MS)
                        .build(),
                )
                .build(),
        )
        p.prepare()
        p.play()
        player = p
    }

    fun stop() {
        player?.release()
        player = null
    }
}
