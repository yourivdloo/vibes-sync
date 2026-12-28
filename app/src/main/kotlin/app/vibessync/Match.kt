package app.vibessync

import kotlin.math.abs

/** Een muziekbestand in een map, met wat Android over de tags weet (als de app die mag lezen). */
data class LocalFile(
    val name: String,
    val title: String? = null,
    val artist: String? = null,
    val durationMs: Long = 0,
    /** Het bestand in de mapkiezer, om het op jouw verzoek te kunnen vervangen. */
    val docId: String? = null,
) {
    /** Voorbewerkte vormen, één keer uitgerekend, zodat vergelijken snel gaat. */
    internal val prepared by lazy { Match.prepare(this) }
}

/**
 * Bepaalt of een Spotify-nummer al als bestand in een map staat. Liever een keer te voorzichtig
 * (dan wordt er niets dubbel gedownload) dan dat twee verschillende nummers voor hetzelfde doorgaan.
 *
 * Een bestand telt als hetzelfde nummer als:
 *  1. de bestandsnaam precies "Artiest - Titel" is (zoals spotDL en Vibes Sync ze maken), of
 *  2. de titel gelijk is na het weglaten van toevoegingen als "(Official Video)", "[HQ Edit]",
 *     "- 2004 Remaster" en "feat. ...", én een van de artiesten in de bestandsnaam of de tags staat.
 *     Zonder enige artiest moet de duur op 3 seconden na kloppen.
 * Verschilt de duur meer dan 20 seconden, dan is het een andere versie en telt het niet.
 * Remixes, live- en akoestische versies hebben een andere titel en tellen dus ook niet.
 */
object Match {
    private val junkWords = listOf(
        "official", "video", "videoclip", "clip", "audio", "lyrics", "lyric", "letra", "visualizer", "visualiser",
        "hq", "hd", "4k", "out now", "preview", "explicit", "clean", "music video", "tekst", "remaster", "remastered",
    )
    private val junk = Regex(
        """\s*[(\[][^)\]]*\b(${junkWords.joinToString("|") { Regex.escape(it) }})\b[^)\]]*[)\]]""",
        RegexOption.IGNORE_CASE,
    )
    private val featTail = Regex("""\s+(feat\.?|ft\.?|featuring)\s.*$""", RegexOption.IGNORE_CASE)

    /** Titel zonder toevoegingen, als vergelijkingssleutel. */
    fun titleKey(title: String): String {
        var t = Matcher.cleanTitle(title)
        repeat(3) { t = junk.replace(t, "") }
        t = featTail.replace(t, "")
        return Store.norm(t)
    }

    fun artistKeys(artist: String): List<String> =
        artist.split(Regex(""",\s*|\s+&\s+|\s+x\s+|\s+and\s+""", RegexOption.IGNORE_CASE))
            .map { Store.norm(it) }.filter { it.length >= 2 }

    internal class Prepared(
        val exactKey: String,
        /** (artiest-tekst of null, titelsleutel) voor elke manier om de naam te lezen. */
        val readings: List<Pair<String?, String>>,
        val tagArtist: String?,
        val durationMs: Long,
    )

    internal fun prepare(f: LocalFile): Prepared {
        val base = f.name.substringBeforeLast('.')
        val readings = ArrayList<Pair<String?, String>>()
        val parts = base.split(" - ", limit = 2)
        if (parts.size == 2) {
            readings += Store.norm(parts[0]) to titleKey(parts[1]) // "Artiest - Titel"
            readings += Store.norm(parts[1]) to titleKey(parts[0]) // "Titel - Artiest" komt ook voor
        }
        readings += null to titleKey(base)
        val tagTitle = f.title?.takeIf { it.isNotBlank() && it != base }
        if (tagTitle != null) readings += null to titleKey(tagTitle)
        val tagArtist = f.artist?.takeIf { it.isNotBlank() && !it.contains("<unknown>") }?.let { Store.norm(it) }
        return Prepared(Store.keyOfFile(f.name), readings.filter { it.second.isNotEmpty() }.distinct(), tagArtist, f.durationMs)
    }

    /** Voorbewerkt Spotify-nummer. */
    class Wanted(val title: String, val artist: String, val durationMs: Long) {
        val exactKey = Store.key(artist, title)
        val titleKey = titleKey(title)
        val artists = artistKeys(artist)
    }

    fun wanted(t: SpTrack) = Wanted(t.title, t.artist, t.durationMs)
    fun wanted(t: LocalTrack) = Wanted(t.title, t.artist, 0)

    fun matches(w: Wanted, f: LocalFile): Boolean {
        val p = f.prepared
        val known = w.durationMs > 0 && p.durationMs > 0
        val diff = if (known) abs(w.durationMs - p.durationMs) else 0
        if (known && diff > 20_000) return false
        if (p.exactKey == w.exactKey) return true
        if (w.titleKey.isEmpty()) return false
        for ((fileArtist, title) in p.readings) {
            if (title != w.titleKey) continue
            val artistText = listOfNotNull(fileArtist, p.tagArtist).joinToString(" ")
            if (artistText.isNotEmpty()) {
                if (w.artists.any { artistText.contains(it) }) return true
            } else if (known && diff <= 3_000) {
                return true
            }
        }
        return false
    }

    fun find(w: Wanted, files: List<LocalFile>): LocalFile? = files.firstOrNull { matches(w, it) }
}
