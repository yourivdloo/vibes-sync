package app.vibessync

import java.io.ByteArrayOutputStream
import java.io.File

/** Schrijft titel, artiest, album, hoes en songtekst in een mp3 (ID3v2.3), zodat elke speler ze toont. */
object Id3 {
    /**
     * [keep]: songtekst-frames uit het vorige bestand (bij een andere versie), die gaan dan mee
     * in plaats van [lyrics].
     */
    fun write(
        file: File, title: String, artist: String, album: String?, cover: ByteArray?,
        lyrics: FoundLyrics? = null, keep: List<Pair<String, ByteArray>> = emptyList(), gain: String? = null,
    ) {
        val audio = stripTag(file.readBytes())
        val frames = ByteArrayOutputStream()
        frames.write(text("TIT2", title))
        frames.write(text("TPE1", artist))
        if (!album.isNullOrBlank()) frames.write(text("TALB", album))
        if (cover != null && cover.isNotEmpty()) frames.write(picture(cover))
        if (keep.isNotEmpty()) keep.forEach { (id, data) -> frames.write(frame(id, data, 3)) }
        else if (lyrics != null) lyricFrames(lyrics, version = 3).forEach { frames.write(it) }
        if (gain != null) frames.write(gainFrame(gain, 3))
        val body = frames.toByteArray()

        val tmp = File(file.parentFile, file.name + ".tag")
        tmp.outputStream().use { out ->
            out.write(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0))
            out.write(syncsafe(body.size))
            out.write(body)
            out.write(audio)
        }
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    /** Hoeveel bytes de ID3v2-tag aan het begin beslaat (0 als er geen is), uit de eerste 10 bytes. */
    fun tagLength(head: ByteArray): Int {
        if (head.size < 10 || head[0] != 'I'.code.toByte() || head[1] != 'D'.code.toByte() || head[2] != '3'.code.toByte()) return 0
        return 10 + (((head[6].toInt() and 0x7F) shl 21) or ((head[7].toInt() and 0x7F) shl 14) or
            ((head[8].toInt() and 0x7F) shl 7) or (head[9].toInt() and 0x7F))
    }

    /** Laat een bestaande ID3v2-tag aan het begin weg. */
    fun stripTag(b: ByteArray): ByteArray {
        if (b.size < 10 || b[0] != 'I'.code.toByte() || b[1] != 'D'.code.toByte() || b[2] != '3'.code.toByte()) return b
        val size = ((b[6].toInt() and 0x7F) shl 21) or ((b[7].toInt() and 0x7F) shl 14) or
            ((b[8].toInt() and 0x7F) shl 7) or (b[9].toInt() and 0x7F)
        val footer = if (b[5].toInt() and 0x10 != 0) 10 else 0
        val end = (10 + size + footer).coerceAtMost(b.size)
        return b.copyOfRange(end, b.size)
    }

    /** Kijkt of er al een songtekst (USLT of SYLT) in de tag staat. */
    fun hasLyrics(b: ByteArray): Boolean = lyricsState(b) != LyricsState.NONE

    enum class LyricsState { NONE, PLAIN, SYNCED }

    private val lrcStamp = Regex("""\[\d{1,3}:\d{2}""")

    /** Geen songtekst, alleen gewone tekst, of met tijden (SYLT, of een USLT in LRC-vorm zoals spotDL die schrijft). */
    fun lyricsState(b: ByteArray): LyricsState {
        val tf = tagFrames(b) ?: return LyricsState.NONE
        if (tf.frames.any { it.id == "SYLT" }) return LyricsState.SYNCED
        val uslt = tf.frames.filter { it.id == "USLT" }
        if (uslt.isEmpty()) return LyricsState.NONE
        val timed = uslt.any { f -> usltText(b.copyOfRange(f.data, f.data + f.size))?.let { lrcStamp.containsMatchIn(it) } == true }
        return if (timed) LyricsState.SYNCED else LyricsState.PLAIN
    }

    /** De songtekst-frames (naam, inhoud), om ze bij een andere versie mee te nemen. */
    fun lyricFramesOf(b: ByteArray): List<Pair<String, ByteArray>> =
        tagFrames(b)?.frames?.filter { it.id == "USLT" || it.id == "SYLT" }?.map { it.id to b.copyOfRange(it.data, it.data + it.size) }.orEmpty()

    private fun usltText(d: ByteArray): String? {
        if (d.size < 5) return null
        val enc = d[0].toInt()
        val wide = enc == 1 || enc == 2
        var p = 4
        if (wide) { while (p + 1 < d.size && !(d[p].toInt() == 0 && d[p + 1].toInt() == 0)) p += 2; p += 2 }
        else { while (p < d.size && d[p].toInt() != 0) p++; p++ }
        if (p >= d.size) return null
        val rest = d.copyOfRange(p, d.size)
        return when (enc) {
            1 -> String(rest, Charsets.UTF_16)
            2 -> String(rest, Charsets.UTF_16BE)
            3 -> String(rest, Charsets.UTF_8)
            else -> String(rest, Charsets.ISO_8859_1)
        }
    }

    /**
     * Dezelfde mp3 met de songtekst erbij; alle andere tags blijven zoals ze waren. Null als het niet
     * veilig kan (oude v2.2-tag of een tag met bijzondere instellingen); dan laten we het bestand met rust.
     */
    fun addLyrics(b: ByteArray, lyrics: FoundLyrics, onlySynced: Boolean = false): ByteArray? {
        val hasTag = b.size >= 10 && b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte()
        val tf = if (hasTag) tagFrames(b) ?: return null else null
        val version = tf?.version ?: 3
        val body = ByteArrayOutputStream()
        tf?.let { body.write(b, it.start, it.end - it.start) }
        // onlySynced: er staat al gewone tekst in; die blijft, alleen de getimede versie komt erbij.
        lyricFrames(lyrics, version).filter { !onlySynced || String(it, 0, 4, Charsets.ISO_8859_1) == "SYLT" }.forEach { body.write(it) }
        val bytes = body.toByteArray()
        val audio = if (hasTag) stripTag(b) else b
        val out = ByteArrayOutputStream(bytes.size + audio.size + 10)
        out.write(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), version.toByte(), 0, 0))
        out.write(syncsafe(bytes.size))
        out.write(bytes)
        out.write(audio)
        return out.toByteArray()
    }

    const val GAIN_KEY = "REPLAYGAIN_TRACK_GAIN"

    /** Staat er al een ReplayGain-waarde in de tag. */
    fun hasGain(b: ByteArray): Boolean {
        val tf = tagFrames(b) ?: return false
        return tf.frames.any { f ->
            f.id == "TXXX" && f.size > 1 && txxxKey(b, f.data, f.size).equals(GAIN_KEY, ignoreCase = true)
        }
    }

    private fun txxxKey(b: ByteArray, data: Int, size: Int): String {
        val enc = b[data].toInt()
        val raw = b.copyOfRange(data + 1, data + size)
        return when (enc) {
            1, 2 -> {
                var end = 0
                while (end + 1 < raw.size && !(raw[end].toInt() == 0 && raw[end + 1].toInt() == 0)) end += 2
                String(raw, 0, end, if (enc == 1) Charsets.UTF_16 else Charsets.UTF_16BE)
            }
            else -> String(raw, 0, raw.indexOf(0).let { if (it < 0) raw.size else it }, if (enc == 3) Charsets.UTF_8 else Charsets.ISO_8859_1)
        }
    }

    /** Dezelfde mp3 met de ReplayGain-waarde erbij; null als het niet veilig kan. */
    fun addGain(b: ByteArray, gain: String): ByteArray? {
        val hasTag = b.size >= 10 && b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte()
        val tf = if (hasTag) tagFrames(b) ?: return null else null
        val version = tf?.version ?: 3
        val body = ByteArrayOutputStream()
        tf?.let { body.write(b, it.start, it.end - it.start) }
        body.write(gainFrame(gain, version))
        val bytes = body.toByteArray()
        val audio = if (hasTag) stripTag(b) else b
        val out = ByteArrayOutputStream(bytes.size + audio.size + 10)
        out.write(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), version.toByte(), 0, 0))
        out.write(syncsafe(bytes.size))
        out.write(bytes)
        out.write(audio)
        return out.toByteArray()
    }

    private fun gainFrame(gain: String, version: Int) =
        frame("TXXX", byteArrayOf(0) + GAIN_KEY.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) + gain.toByteArray(Charsets.ISO_8859_1), version)

    /** Waar de frames in de tag staan (zonder opvulling) en welke er zijn. */
    private class Frame(val id: String, val data: Int, val size: Int)
    private class TagFrames(val version: Int, val start: Int, val end: Int, val frames: List<Frame>)

    private fun tagFrames(b: ByteArray): TagFrames? {
        if (b.size < 10 || b[0] != 'I'.code.toByte() || b[1] != 'D'.code.toByte() || b[2] != '3'.code.toByte()) return null
        val ver = b[3].toInt()
        // Alleen v2.3/v2.4 zonder "unsynchronisation", uitgebreide kop of voettekst: die kunnen we veilig aanvullen.
        if (ver != 3 && ver != 4) return null
        if (b[5].toInt() and 0xF0 != 0) return null
        val tagEnd = (10 + ((b[6].toInt() and 0x7F) shl 21 or ((b[7].toInt() and 0x7F) shl 14) or
            ((b[8].toInt() and 0x7F) shl 7) or (b[9].toInt() and 0x7F))).coerceAtMost(b.size)
        val frames = ArrayList<Frame>()
        var p = 10
        while (p + 10 <= tagEnd) {
            if (b[p].toInt() == 0) break // opvulling
            val id = String(b, p, 4, Charsets.ISO_8859_1)
            val size = if (ver == 4) {
                ((b[p + 4].toInt() and 0x7F) shl 21) or ((b[p + 5].toInt() and 0x7F) shl 14) or
                    ((b[p + 6].toInt() and 0x7F) shl 7) or (b[p + 7].toInt() and 0x7F)
            } else {
                ((b[p + 4].toInt() and 0xFF) shl 24) or ((b[p + 5].toInt() and 0xFF) shl 16) or
                    ((b[p + 6].toInt() and 0xFF) shl 8) or (b[p + 7].toInt() and 0xFF)
            }
            if (size <= 0 || p + 10 + size > tagEnd) return null // kapotte tag: niet aanraken
            frames += Frame(id, p + 10, size)
            p += 10 + size
        }
        return TagFrames(ver, 10, p, frames)
    }

    /**
     * Songtekst zoals spotDL hem schrijft, zodat Vibes MP3 en andere spelers hem snappen:
     * USLT met de gewone tekst en, als er tijden zijn, SYLT met de tijd per regel in milliseconden.
     */
    private fun lyricFrames(l: FoundLyrics, version: Int): List<ByteArray> {
        val utf16 = { s: String -> s.toByteArray(Charsets.UTF_16) + byteArrayOf(0, 0) }
        val lang = "XXX".toByteArray(Charsets.ISO_8859_1)
        val out = ArrayList<ByteArray>()
        val uslt = ByteArrayOutputStream()
        uslt.write(1); uslt.write(lang); uslt.write(utf16("")); uslt.write(l.plain.toByteArray(Charsets.UTF_16))
        out += frame("USLT", uslt.toByteArray(), version)
        if (l.synced.isNotEmpty()) {
            val sylt = ByteArrayOutputStream()
            sylt.write(1); sylt.write(lang)
            sylt.write(2) // tijden in milliseconden
            sylt.write(1) // soort: songtekst
            sylt.write(utf16(""))
            l.synced.forEach { (ms, line) ->
                sylt.write(utf16(line))
                sylt.write(byteArrayOf((ms ushr 24).toByte(), (ms ushr 16).toByte(), (ms ushr 8).toByte(), ms.toByte()))
            }
            out += frame("SYLT", sylt.toByteArray(), version)
        }
        return out
    }

    private fun syncsafe(n: Int) = byteArrayOf(
        ((n shr 21) and 0x7F).toByte(), ((n shr 14) and 0x7F).toByte(),
        ((n shr 7) and 0x7F).toByte(), (n and 0x7F).toByte(),
    )

    private fun frame(id: String, data: ByteArray, version: Int = 3): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        val n = data.size
        // v2.4 schrijft de framegrootte "syncsafe", v2.3 gewoon.
        if (version == 4) out.write(syncsafe(n))
        else out.write(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
        out.write(byteArrayOf(0, 0))
        out.write(data)
        return out.toByteArray()
    }

    private fun text(id: String, value: String): ByteArray {
        // Codering 1 = UTF-16 met BOM, zodat ook é, ø en emoji goed komen.
        val data = byteArrayOf(1) + value.toByteArray(Charsets.UTF_16) + byteArrayOf(0, 0)
        return frame(id, data)
    }

    private fun picture(img: ByteArray): ByteArray {
        val png = img.size > 4 && img[0] == 0x89.toByte() && img[1] == 'P'.code.toByte()
        val mime = if (png) "image/png" else "image/jpeg"
        val out = ByteArrayOutputStream()
        out.write(0) // ISO-8859-1
        out.write(mime.toByteArray(Charsets.ISO_8859_1))
        out.write(0)
        out.write(3) // voorkant
        out.write(0) // lege beschrijving
        out.write(img)
        return frame("APIC", out.toByteArray())
    }
}
