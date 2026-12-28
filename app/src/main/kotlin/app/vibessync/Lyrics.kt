package app.vibessync

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

/** Een songtekst: gewone tekst en, als die er is, de getimede versie als (ms, regel). */
data class FoundLyrics(val plain: String, val synced: List<Pair<Long, String>>)

/**
 * Songteksten van LRCLIB (lrclib.net): gratis, zonder sleutel, vaak met tijden per regel.
 * Zoekt op titel, artiest, album en duur van Spotify. Instrumentale nummers krijgen niets.
 */
object Lrclib {
    private const val BASE = "https://lrclib.net/api"
    // LRCLIB vraagt om een herkenbare app-naam in de User-Agent.
    private const val UA = "VibesSync/1.0 (Android)"

    fun find(title: String, artist: String, album: String?, durationMs: Long): FoundLyrics? {
        val mainArtist = artist.split(", ").first()
        val secs = (durationMs / 1000.0).let { Math.round(it) }
        // Eerst het precieze adres (titel + artiest + album + duur); anders zoeken en zelf de duur vergelijken.
        if (!album.isNullOrBlank()) {
            get("$BASE/get?track_name=${enc(title)}&artist_name=${enc(mainArtist)}&album_name=${enc(album)}&duration=$secs")
                ?.let { JSONObject(it) }?.let { parse(it) }?.let { return it }
        }
        val found = get("$BASE/search?track_name=${enc(title)}&artist_name=${enc(mainArtist)}")?.let { JSONArray(it) } ?: return null
        val hits = (0 until found.length()).map { found.getJSONObject(it) }
            // Zelfde nummer = duur hooguit 3 seconden anders.
            .filter { abs(it.optDouble("duration", -100.0) - durationMs / 1000.0) <= 3.0 }
        if (hits.any { it.optBoolean("instrumental") }) return null
        val best = hits.firstOrNull { !it.isNull("syncedLyrics") } ?: hits.firstOrNull { !it.isNull("plainLyrics") } ?: return null
        return parse(best)
    }

    private fun parse(o: JSONObject): FoundLyrics? {
        if (o.optBoolean("instrumental")) return null
        val synced = o.optString("syncedLyrics").takeIf { !o.isNull("syncedLyrics") }?.let(::parseLrc).orEmpty()
        val plain = o.optString("plainLyrics").takeIf { !o.isNull("plainLyrics") && it.isNotBlank() }
            ?: synced.joinToString("\n") { it.second }.takeIf { it.isNotBlank() }
            ?: return null
        return FoundLyrics(plain.trim(), synced)
    }

    private val stamp = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")

    /** "[01:02.34] regel" naar (62340, "regel"). */
    fun parseLrc(text: String): List<Pair<Long, String>> {
        val out = ArrayList<Pair<Long, String>>()
        text.lines().forEach { line ->
            val times = stamp.findAll(line).toList()
            if (times.isEmpty()) return@forEach
            val rest = line.substring(times.last().range.last + 1).trim()
            times.forEach { m ->
                val frac = m.groupValues[3]
                val ms = when (frac.length) { 0 -> 0; 1 -> frac.toInt() * 100; 2 -> frac.toInt() * 10; else -> frac.take(3).toInt() }
                out += (m.groupValues[1].toLong() * 60_000 + m.groupValues[2].toLong() * 1000 + ms) to rest
            }
        }
        return out.sortedBy { it.first }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** De pagina, of null als LRCLIB het nummer niet heeft (404). Andere fouten gooien door. */
    private fun get(url: String): String? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 20_000
        c.setRequestProperty("User-Agent", UA)
        try {
            val code = c.responseCode
            if (code == 404) return null
            if (code !in 200..299) error("HTTP $code van lrclib.net")
            return c.inputStream.use { String(it.readBytes(), Charsets.UTF_8) }
        } finally {
            c.disconnect()
        }
    }
}
