package app.vibessync

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import kotlin.math.abs

/** Een nummer zoals het in de Spotify-playlist staat. */
data class SpTrack(val title: String, val artist: String, val durationMs: Long, val uri: String)

enum class Kind(val path: String, val label: String) {
    PLAYLIST("playlist", "Playlist"),
    ALBUM("album", "Album"),
    TRACK("track", "Nummer"),
}

/** Spotify laat deze lijst niet zien: privé, verwijderd of een verkeerde link. */
class NotPublic(val kind: Kind) : Exception(
    when (kind) {
        Kind.PLAYLIST -> "Deze playlist is privé of bestaat niet meer. Maak hem openbaar in Spotify en probeer het opnieuw."
        Kind.ALBUM -> "Dit album bestaat niet (meer) op Spotify."
        Kind.TRACK -> "Dit nummer bestaat niet (meer) op Spotify."
    },
)

/** Wat er achter een Spotify-link zit: een playlist, een album of één nummer. */
data class SpLink(val kind: Kind, val id: String)

data class SpPlaylist(
    val id: String,
    val name: String,
    val cover: String?,
    val tracks: List<SpTrack>,
    val kind: Kind = Kind.PLAYLIST,
    val subtitle: String = "",
) {
    /** De openbare Spotify-pagina toont maximaal 100 nummers. */
    val maybeCapped get() = kind == Kind.PLAYLIST && tracks.size >= 100

    /** De map onder Muziek waar de nummers in komen. */
    val folderName get() = when (kind) {
        Kind.PLAYLIST -> name
        Kind.ALBUM -> if (subtitle.isBlank()) name else "$subtitle - $name"
        Kind.TRACK -> "Losse nummers"
    }
}

/** Een zoekresultaat van YouTube Music. */
data class YtHit(
    val videoId: String,
    val title: String,
    val artist: String,
    val album: String?,
    val durationMs: Long,
    val thumb: String?,
)

object Http {
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Safari/537.36"

    fun get(url: String): String = String(bytes(url), Charsets.UTF_8)

    /** Volgt doorverwijzingen en geeft het eindadres plus de pagina terug. */
    fun getFollow(url: String): Pair<String, String> {
        var current = url
        repeat(5) {
            val c = URL(current).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 20_000
            c.readTimeout = 20_000
            c.setRequestProperty("User-Agent", UA)
            try {
                val code = c.responseCode
                val next = c.getHeaderField("Location")
                if (code in 300..399 && next != null) {
                    current = URL(URL(current), next).toString()
                } else {
                    val body = (if (code in 200..299) c.inputStream else c.errorStream)
                        ?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
                    return current to body
                }
            } finally {
                c.disconnect()
            }
        }
        return current to ""
    }

    fun bytes(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000
        c.readTimeout = 20_000
        c.useCaches = false
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Cache-Control", "no-cache")
        c.setRequestProperty("Pragma", "no-cache")
        try {
            if (c.responseCode !in 200..299) error("HTTP ${c.responseCode} van ${URL(url).host}")
            return c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    fun postJson(url: String, body: JSONObject, headers: Map<String, String> = emptyMap()): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000
        c.readTimeout = 20_000
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Content-Type", "application/json")
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            if (c.responseCode !in 200..299) error("HTTP ${c.responseCode} van ${URL(url).host}")
            return JSONObject(c.inputStream.use { String(it.readBytes(), Charsets.UTF_8) })
        } finally {
            c.disconnect()
        }
    }
}

object Spotify {
    private val linkPattern = Regex("""(playlist|album|track)[/:]([A-Za-z0-9]{22})""")
    private val shortPattern = Regex("""https?://spotify\.link/[A-Za-z0-9]+""")
    private val nextData = Regex(
        """<script id="__NEXT_DATA__" type="application/json">(.*?)</script>""",
        RegexOption.DOT_MATCHES_ALL,
    )

    fun parseLink(text: String): SpLink? {
        val m = linkPattern.find(text) ?: return null
        val kind = Kind.entries.first { it.path == m.groupValues[1] }
        return SpLink(kind, m.groupValues[2])
    }

    /** Een korte spotify.link wijst door naar de gewone link; die zoeken we op. */
    fun isShortLink(text: String) = shortPattern.containsMatchIn(text)

    fun resolve(text: String): SpLink? {
        parseLink(text)?.let { return it }
        val short = shortPattern.find(text)?.value ?: return null
        val (finalUrl, body) = Http.getFollow(short)
        return parseLink(finalUrl) ?: parseLink(body)
    }

    /** Leest de openbare embed-pagina; daarvoor is geen Spotify-account of ontwikkelaarssleutel nodig. */
    fun fetch(link: SpLink): SpPlaylist =
        parseEmbed(link, Http.get("https://open.spotify.com/embed/${link.kind.path}/${link.id}?_=${System.currentTimeMillis()}"))

    fun parseEmbed(link: SpLink, html: String): SpPlaylist {
        val json = nextData.find(html)?.groupValues?.get(1)
            ?: error("Spotify gaf een onverwachte pagina terug. Is de ${link.kind.label.lowercase()} openbaar?")
        // Een privé-playlist ziet er voor ons hetzelfde uit als een die niet (meer) bestaat: een "404"-pagina.
        val state = JSONObject(json).getJSONObject("props").getJSONObject("pageProps").optJSONObject("state")
            ?: throw NotPublic(link.kind)
        val entity = state.getJSONObject("data").getJSONObject("entity")
        val name = entity.optString("name", entity.optString("title", link.kind.label))
        val cover = entity.optJSONObject("coverArt")?.optJSONArray("sources")
            ?.let { s -> if (s.length() > 0) s.getJSONObject(0).optString("url") else null }
            ?: biggestImage(entity.optJSONObject("visualIdentity")?.optJSONArray("image"))

        if (link.kind == Kind.TRACK) {
            val artists = entity.optJSONArray("artists") ?: JSONArray()
            val artist = (0 until artists.length()).joinToString(", ") { artists.getJSONObject(it).optString("name") }
            val t = SpTrack(name, artist, entity.optLong("duration"), entity.optString("uri"))
            return SpPlaylist(link.id, name, cover, listOf(t), Kind.TRACK, artist)
        }

        val list = entity.optJSONArray("trackList") ?: JSONArray()
        val tracks = (0 until list.length()).map { list.getJSONObject(it) }
            .filter { it.optString("entityType", "track") == "track" }
            .map {
                SpTrack(
                    title = it.getString("title"),
                    artist = it.optString("subtitle"),
                    durationMs = it.optLong("duration"),
                    uri = it.optString("uri"),
                )
            }
        val subtitle = if (link.kind == Kind.ALBUM) entity.optString("subtitle") else ""
        return SpPlaylist(link.id, name, cover, tracks, link.kind, subtitle)
    }

    private fun biggestImage(images: JSONArray?): String? {
        if (images == null || images.length() == 0) return null
        return (0 until images.length()).map { images.getJSONObject(it) }
            .maxByOrNull { it.optInt("maxWidth") }?.optString("url")
    }
}

object YtMusic {
    private const val SONGS = "EgWKAQIIAWoMEA4QChADEAQQCRAF"

    fun search(query: String): List<YtHit> {
        val body = JSONObject()
            .put("context", JSONObject().put("client", JSONObject()
                .put("clientName", "WEB_REMIX")
                .put("clientVersion", "1.20251110.01.00")
                .put("hl", "en")
                .put("gl", "US")))
            .put("query", query)
            .put("params", SONGS)
        val res = Http.postJson(
            "https://music.youtube.com/youtubei/v1/search?prettyPrint=false",
            body,
            mapOf("Origin" to "https://music.youtube.com"),
        )
        return parse(res)
    }

    fun parse(res: JSONObject): List<YtHit> {
        val out = ArrayList<YtHit>()
        val sections = res.optJSONObject("contents")?.optJSONObject("tabbedSearchResultsRenderer")
            ?.optJSONArray("tabs")?.optJSONObject(0)?.optJSONObject("tabRenderer")
            ?.optJSONObject("content")?.optJSONObject("sectionListRenderer")?.optJSONArray("contents")
            ?: return out
        for (i in 0 until sections.length()) {
            val shelf = sections.getJSONObject(i).optJSONObject("musicShelfRenderer") ?: continue
            val items = shelf.optJSONArray("contents") ?: continue
            for (j in 0 until items.length()) {
                val r = items.getJSONObject(j).optJSONObject("musicResponsiveListItemRenderer") ?: continue
                val videoId = r.optJSONObject("playlistItemData")?.optString("videoId")
                    ?.takeIf { it.isNotEmpty() } ?: continue
                val cols = r.optJSONArray("flexColumns") ?: continue
                fun col(n: Int): String {
                    val runs = cols.optJSONObject(n)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                        ?.optJSONObject("text")?.optJSONArray("runs") ?: return ""
                    return (0 until runs.length()).joinToString("") { runs.getJSONObject(it).optString("text") }
                }
                val title = col(0)
                // "Artiest • Album • 4:33"
                val parts = col(1).split(" • ")
                val duration = parseDuration(parts.lastOrNull() ?: "")
                val artist = parts.firstOrNull() ?: ""
                val album = if (parts.size >= 3) parts[parts.size - 2] else null
                val thumbs = r.optJSONObject("thumbnail")?.optJSONObject("musicThumbnailRenderer")
                    ?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                val thumb = thumbs?.let { if (it.length() > 0) it.getJSONObject(it.length() - 1).optString("url") else null }
                    ?.replace(Regex("""=w\d+-h\d+.*$"""), "=w544-h544-l90-rj")
                out += YtHit(videoId, title, artist, album, duration, thumb)
            }
        }
        return out
    }

    fun parseDuration(s: String): Long {
        val p = s.trim().split(":").map { it.toLongOrNull() ?: return 0 }
        return p.fold(0L) { acc, v -> acc * 60 + v } * 1000
    }
}

/** Kiest het YouTube Music-resultaat dat het best bij het Spotify-nummer past. */
object Matcher {
    private val unwanted = listOf(
        "live", "cover", "karaoke", "instrumental", "remix", "sped up", "slowed", "nightcore", "acoustic", "8d",
    )

    /** Haalt toevoegingen als "- 2004 Remaster" weg; die staan zelden in de titel op YouTube. */
    fun cleanTitle(t: String): String = t
        .replace(Regex("""\s+-\s+.*\bremaster(ed)?\b.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*[(\[](feat\.?|ft\.?|with)\s[^)\]]*[)\]]""", RegexOption.IGNORE_CASE), "")
        .trim()

    fun query(t: SpTrack): String = "${t.artist} ${cleanTitle(t.title)}"

    private fun words(s: String): Set<String> =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("""\p{M}"""), "")
            .split(Regex("""[^\p{L}\p{N}]+"""))
            .filter { it.isNotEmpty() }
            .toSet()

    private fun overlap(a: Set<String>, b: Set<String>): Double =
        if (a.isEmpty() || b.isEmpty()) 0.0 else a.intersect(b).size.toDouble() / a.union(b).size

    fun score(sp: SpTrack, hit: YtHit): Double {
        val spTitle = words(cleanTitle(sp.title))
        val ytTitle = words(cleanTitle(hit.title))
        val title = overlap(spTitle, ytTitle)
        val spArtist = words(sp.artist)
        val artist = if (spArtist.isEmpty()) 0.0 else spArtist.intersect(words(hit.artist)).size.toDouble() / spArtist.size
        val diff = abs(sp.durationMs - hit.durationMs) / 1000
        val duration = when {
            hit.durationMs == 0L -> 0.3
            diff <= 3 -> 1.0
            diff <= 10 -> 0.8
            diff <= 30 -> 0.4
            else -> 0.0
        }
        val spFull = sp.title.lowercase()
        val ytFull = hit.title.lowercase()
        val penalty = if (unwanted.any { Regex("""\b$it\b""").containsMatchIn(ytFull) && !spFull.contains(it) }) 0.3 else 0.0
        return title * 0.45 + artist * 0.3 + duration * 0.25 - penalty
    }

    /** Het beste resultaat, of null als niets goed genoeg lijkt. */
    fun best(sp: SpTrack, hits: List<YtHit>): Pair<YtHit, Double>? =
        hits.map { it to score(sp, it) }.maxByOrNull { it.second }?.takeIf { it.second >= 0.55 }
}
