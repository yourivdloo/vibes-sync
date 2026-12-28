package app.vibessync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Normalizer

/** Een nummer zoals het de vorige keer in de map is gezet (volgens spotDL of volgens ons). */
data class LocalTrack(val id: String, val title: String, val artist: String, val cover: String? = null) {
    val key get() = Store.key(artist, title)
}

/** Wat er bij een map hoort: welke Spotify-lijst en welke nummers erin horen. */
data class Snapshot(
    val link: SpLink?,
    val name: String,
    val tracks: List<LocalTrack>,
    val origin: Origin,
    val cover: String? = null,
    /** Zelf gekozen YouTube-versies per Spotify-nummer (id), zodat een volgende sync ze niet terugdraait. */
    val picks: Map<String, YtHit> = emptyMap(),
    /** Doet mee met het nachtelijk bijwerken. */
    val auto: Boolean = false,
)

enum class Origin { SPOTDL, VIBES }

/** Een map in de hoofdmap, met wat er nu echt in staat. */
data class LocalFolder(
    val name: String,
    val docId: String,
    val snapshot: Snapshot?,
    val files: List<LocalFile>,
) {
    val audioCount get() = files.size
    val linked get() = snapshot?.link != null

    /** Hoeveel nummers van de vorige sync er nog in staan (zonder internet uit te rekenen). */
    val present by lazy { snapshot?.tracks?.count { has(Match.wanted(it)) } ?: 0 }
    val total get() = snapshot?.tracks?.size ?: 0

    fun has(w: Match.Wanted) = Match.find(w, files) != null
}

/** Waar een playlist terechtkomt, en waarom. */
enum class TargetKind {
    /** Map met een sync-bestand van deze playlist. */
    LINKED,
    /** Map waar al een groot deel van de nummers in staat. */
    CONTENT,
    /** Map met (bijna) dezelfde naam als de playlist. */
    SAME_NAME,
    /** Zelf gekozen in de app. */
    CHOSEN,
    NEW,
}

data class Target(val folderName: String, val folder: LocalFolder?, val kind: TargetKind)

/** Een map waar je de playlist in zou kunnen zetten, met hoeveel er al in staat. */
data class FolderOption(val folder: LocalFolder, val present: Int, val ownedBy: String?)

/** Een nummer dat meer dan eens in de Spotify-lijst staat: elke plek (vanaf 1) met het nummer daar. */
data class Dupe(val entries: List<Pair<Int, SpTrack>>) {
    val track get() = entries.first().second
    /** Op Spotify echt verschillende nummers (bijv. single en albumversie) met dezelfde naam. */
    val differentIds get() = entries.map { Store.trackId(it.second.uri) }.toSet().size > 1
}

/** Het verschil tussen Spotify en wat er in de map staat. */
data class Diff(
    val target: Target,
    val present: List<SpTrack>,
    val missing: List<SpTrack>,
    /** Stond de vorige keer in de playlist, staat nu niet meer op Spotify. Blijft gewoon staan. */
    val removed: List<LocalTrack>,
    /** Nummers die meer dan eens in de Spotify-lijst staan; die tellen en downloaden we één keer. */
    val dupes: List<Dupe>,
    /** Alle mappen, met de beste kandidaat bovenaan. */
    val options: List<FolderOption>,
) {
    /** Hoeveel plekken in de lijst er "te veel" zijn door dubbele nummers. */
    val duplicates get() = dupes.sumOf { it.entries.size - 1 }
}

object Store {
    /** Ons sync-bestand. Bewust geen punt ervoor: verborgen bestanden ziet de mapkiezer mogelijk niet. */
    const val SIDECAR = "vibes-sync.json"
    private const val OLD_SIDECAR = ".vibes-sync.json"

    fun isSidecar(name: String) = name == SIDECAR || name == OLD_SIDECAR
    private val audioExt = setOf("mp3", "m4a", "flac", "ogg", "opus", "wav", "aac")

    /** Bestandsnaam zoals spotDL hem maakt: "Artiest1, Artiest2 - Titel". */
    fun fileName(t: SpTrack) = Sync.safe("${t.artist} - ${t.title}") + ".mp3"

    /** Vergelijkingssleutel: zonder hoofdletters, accenten en leestekens, zodat kleine verschillen niet uitmaken. */
    fun key(artist: String, title: String) = norm("$artist - $title")

    fun keyOfFile(name: String) = norm(name.substringBeforeLast('.'))

    fun norm(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("""\p{M}"""), "")
            .filter { it.isLetterOrDigit() }

    fun isAudio(name: String) = name.substringAfterLast('.', "").lowercase() in audioExt

    fun trackId(uriOrUrl: String): String =
        Regex("""track[/:]([A-Za-z0-9]{22})""").find(uriOrUrl)?.groupValues?.get(1) ?: uriOrUrl

    /** Leest een sync-bestand van spotDL (de .spotdl naast de mp3's). */
    fun parseSpotdl(json: String): Snapshot? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val query = o.optJSONArray("query") ?: JSONArray()
        val link = (0 until query.length()).firstNotNullOfOrNull { Spotify.parseLink(query.optString(it)) }
        val songs = o.optJSONArray("songs") ?: JSONArray()
        val tracks = (0 until songs.length()).map { songs.getJSONObject(it) }.map { s ->
            val artists = s.optJSONArray("artists")
            val artist = if (artists != null && artists.length() > 0) {
                (0 until artists.length()).joinToString(", ") { artists.getString(it) }
            } else {
                s.optString("artist")
            }
            LocalTrack(trackId(s.optString("url", s.optString("song_id"))), s.optString("name"), artist, s.optString("cover_url").ifEmpty { null })
        }
        val name = (0 until songs.length()).firstNotNullOfOrNull { songs.getJSONObject(it).optString("list_name").ifEmpty { null } } ?: ""
        return Snapshot(link, name, tracks, Origin.SPOTDL, tracks.firstOrNull()?.cover)
    }

    fun parseSidecar(json: String): Snapshot? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val list = o.optJSONArray("tracks") ?: JSONArray()
        val tracks = (0 until list.length()).map { list.getJSONObject(it) }
            .map { LocalTrack(it.optString("id"), it.optString("title"), it.optString("artist")) }
        val picks = HashMap<String, YtHit>()
        o.optJSONObject("picks")?.let { pk ->
            pk.keys().forEach { k ->
                val h = pk.getJSONObject(k)
                picks[k] = YtHit(
                    h.getString("videoId"), h.optString("title"), h.optString("artist"),
                    h.optString("album").ifEmpty { null }, h.optLong("durationMs"), h.optString("thumb").ifEmpty { null },
                )
            }
        }
        return Snapshot(
            Spotify.parseLink(o.optString("source")), o.optString("name"), tracks, Origin.VIBES,
            o.optString("cover").ifEmpty { null }, picks, o.optBoolean("auto", false),
        )
    }

    /**
     * Ons sync-bestand. Toont Spotify maar 100 nummers, dan houden we de nummers van de vorige keer
     * die we nu niet konden zien erbij, zodat de map niet ineens "kleiner" lijkt.
     */
    fun sidecarJson(
        p: SpPlaylist,
        previous: Snapshot? = null,
        newPicks: Map<String, YtHit> = emptyMap(),
        auto: Boolean? = null,
    ): String {
        val seen = p.tracks.map { trackId(it.uri) }.toSet()
        val kept = if (p.maybeCapped) previous?.tracks.orEmpty().filter { it.id !in seen } else emptyList()
        val picks = previous?.picks.orEmpty() + newPicks
        val o = JSONObject(sidecarJson(p))
        // Alleen meenemen als de vorige keer ook bij deze playlist hoorde.
        val wasAuto = previous?.takeIf { it.link?.id == p.id }?.auto ?: false
        o.put("auto", auto ?: wasAuto)
        val arr = o.getJSONArray("tracks")
        kept.forEach { arr.put(JSONObject().put("id", it.id).put("title", it.title).put("artist", it.artist)) }
        if (picks.isNotEmpty()) {
            o.put("picks", JSONObject().also { pk ->
                picks.forEach { (id, h) ->
                    pk.put(id, JSONObject().put("videoId", h.videoId).put("title", h.title).put("artist", h.artist)
                        .put("album", h.album ?: "").put("durationMs", h.durationMs).put("thumb", h.thumb ?: ""))
                }
            })
        }
        return o.toString(1)
    }

    private fun sidecarJson(p: SpPlaylist): String = JSONObject()
        .put("app", "vibes-sync")
        .put("version", 1)
        .put("source", "https://open.spotify.com/${p.kind.path}/${p.id}")
        .put("name", p.name)
        .put("cover", p.cover ?: "")
        .put("updated", System.currentTimeMillis())
        .put("tracks", JSONArray(p.tracks.map {
            JSONObject().put("id", trackId(it.uri)).put("title", it.title).put("artist", it.artist).put("durationMs", it.durationMs)
        }))
        .toString(1)

    /** Waarde voor [diff]'s keuze als je bewust een nieuwe map wilt. */
    const val NEW_FOLDER = "\u0000nieuw"

    /**
     * Bepaalt in welke map een Spotify-lijst hoort en wat er al staat. Raakt niets aan.
     * Volgorde: zelf gekozen map, gekoppelde map (sync-bestand), map die de nummers al grotendeels
     * bevat, map met (bijna) dezelfde naam, anders een nieuwe map.
     */
    /**
     * Groepeert de plekken in de lijst per nummer: zelfde Spotify-id, of zelfde artiest en titel.
     * Elke groep in volgorde van eerste voorkomen; de eerste plek is het nummer dat we gebruiken.
     */
    fun groups(tracks: List<SpTrack>): List<List<Int>> {
        val groups = ArrayList<MutableList<Int>>()
        val byId = HashMap<String, Int>()
        val byKey = HashMap<String, Int>()
        tracks.forEachIndexed { i, t ->
            val id = trackId(t.uri)
            val k = key(t.artist, t.title)
            val g = byId[id] ?: byKey[k] ?: groups.size.also { groups += ArrayList<Int>() }
            groups[g] += i
            byId.putIfAbsent(id, g)
            byKey.putIfAbsent(k, g)
        }
        return groups
    }

    fun diff(p: SpPlaylist, folders: List<LocalFolder>, chosen: String? = null): Diff {
        // Staat een nummer dubbel in de playlist, dan telt het één keer.
        val groups = groups(p.tracks)
        val unique = groups.map { p.tracks[it.first()] }
        val dupes = groups.filter { it.size > 1 }.map { g -> Dupe(g.map { (it + 1) to p.tracks[it] }) }
        val wanted = unique.associateWith { Match.wanted(it) }

        fun ownedBy(f: LocalFolder): String? =
            f.snapshot?.link?.takeIf { it.id != p.id }?.let { f.snapshot.name.ifBlank { f.name } }

        // Heet een nummer op Spotify inmiddels net anders, dan herkennen we het via het sync-bestand aan het Spotify-id.
        fun inFolder(f: LocalFolder, t: SpTrack): Boolean {
            if (f.has(wanted.getValue(t))) return true
            val old = f.snapshot?.tracks?.firstOrNull { it.id == trackId(t.uri) } ?: return false
            return f.has(Match.wanted(old))
        }

        val options = folders.map { f -> FolderOption(f, unique.count { inFolder(f, it) }, ownedBy(f)) }
            .sortedWith(compareByDescending<FolderOption> { it.present }.thenBy { it.folder.name.lowercase() })

        val linked = if (p.kind == Kind.TRACK) null else folders.firstOrNull { it.snapshot?.link?.id == p.id }
        // Automatisch kiezen op inhoud alleen als vrijwel alles er al staat (80%, en minstens 3): playlists
        // overlappen vaak (relisten_v3 bevat 56 van de 92 nummers van post_v3) en dan moet je zelf kiezen.
        // Bij één nummer is 1 genoeg.
        val needed = if (p.kind == Kind.TRACK) 1 else maxOf(3, (unique.size * 4 + 4) / 5)
        val byContent = options.firstOrNull { it.ownedBy == null && it.present >= needed }
        val nameKey = norm(p.folderName)
        val sameName = folders.firstOrNull { norm(it.name) == nameKey && ownedBy(it) == null }

        val chosenFolder = chosen?.let { c -> folders.firstOrNull { it.name == c } }
        val target = when {
            chosenFolder != null -> Target(
                chosenFolder.name, chosenFolder,
                if (chosenFolder.snapshot?.link?.id == p.id) TargetKind.LINKED else TargetKind.CHOSEN,
            )
            chosen == NEW_FOLDER -> Target(newName(p, folders), null, TargetKind.NEW)
            linked != null -> Target(linked.name, linked, TargetKind.LINKED)
            byContent != null -> Target(byContent.folder.name, byContent.folder, TargetKind.CONTENT)
            sameName != null -> Target(sameName.name, sameName, TargetKind.SAME_NAME)
            else -> Target(newName(p, folders), null, TargetKind.NEW)
        }

        val f = target.folder
        val (present, missing) = if (f == null) emptyList<SpTrack>() to unique else unique.partition { inFolder(f, it) }
        val nowIds = p.tracks.map { trackId(it.uri) }.toSet()
        // Bij een afgekapte lijst (100 nummers) weten we niet wat er echt weg is, dus melden we niets.
        val removed = if (p.maybeCapped || f == null || f.snapshot?.link?.id != p.id) emptyList()
        else f.snapshot.tracks.filter { it.id !in nowIds && f.has(Match.wanted(it)) }
        return Diff(target, present, missing, removed, dupes, options)
    }

    /**
     * Wat er weg mag: nummers die volgens het sync-bestand bij deze playlist hoorden, nu niet meer op
     * Spotify staan, en waarvan het bestand niet ook bij een nummer hoort dat er nog wel in staat.
     */
    fun removable(p: SpPlaylist, d: Diff): List<Pair<LocalTrack, LocalFile>> {
        val f = d.target.folder ?: return emptyList()
        if (d.target.kind != TargetKind.LINKED || p.maybeCapped || p.tracks.isEmpty()) return emptyList()
        val stillUsed = p.tracks.mapNotNull { fileFor(f, it)?.name }.toSet()
        return d.removed.mapNotNull { t -> Match.find(Match.wanted(t), f.files)?.let { t to it } }
            .filter { (_, file) -> file.name !in stillUsed && file.docId != null }
            .distinctBy { it.second.name }
    }

    /** Zo weinig dat het veilig vanzelf mag; anders eerst bevestigen (bijvoorbeeld bij een storing bij Spotify). */
    fun safeToAutoRemove(count: Int, snapshotSize: Int) = count in 1..5 && count <= maxOf(1, snapshotSize / 5)

    /** Het bestand in [f] dat voor dit nummer doorgaat, of null. Zelfde regels als [diff]. */
    fun fileFor(f: LocalFolder, t: SpTrack): LocalFile? {
        Match.find(Match.wanted(t), f.files)?.let { return it }
        val old = f.snapshot?.tracks?.firstOrNull { it.id == trackId(t.uri) } ?: return null
        return Match.find(Match.wanted(old), f.files)
    }

    /** Naam voor een nieuwe map; bestaat die (bijna) al, dan met (2), (3), ... erachter. */
    private fun newName(p: SpPlaylist, folders: List<LocalFolder>): String {
        val base = Sync.safe(p.folderName).ifBlank { "Playlist" }
        val taken = folders.map { norm(it.name) }.toSet()
        if (norm(base) !in taken) return base
        var n = 2
        while (norm("$base ($n)") in taken) n++
        return "$base ($n)"
    }
}

/** Lezen en schrijven in de gekozen hoofdmap via Android's mapkiezer (SAF). */
class Tree(private val ctx: Context, val root: Uri) {
    data class Doc(val id: String, val name: String, val mime: String) {
        val isDir get() = mime == Document.MIME_TYPE_DIR
    }

    private val rootId = DocumentsContract.getTreeDocumentId(root)
    private val cr get() = ctx.contentResolver

    fun uri(docId: String): Uri = DocumentsContract.buildDocumentUriUsingTree(root, docId)

    fun children(docId: String = rootId): List<Doc> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(root, docId)
        val out = ArrayList<Doc>()
        cr.query(uri, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
            while (c.moveToNext()) out += Doc(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "")
        }
        return out
    }

    /** Volume en relatief pad ("Music/relisten_v3/") van een map, zoals Android's mediabibliotheek ze kent. */
    private fun relOf(docId: String): Pair<String, String>? {
        val i = docId.indexOf(':')
        if (i < 0) return null
        val vol = docId.substring(0, i)
        val path = docId.substring(i + 1).trim('/')
        val volume = if (vol == "primary") MediaStore.VOLUME_EXTERNAL_PRIMARY else vol.lowercase()
        return volume to (if (path.isEmpty()) "" else "$path/")
    }

    /**
     * Titel, artiest en duur van alle muziek onder een map, in één keer uit Android's mediabibliotheek.
     * Zonder toestemming om muziek te lezen blijft dit leeg en vergelijken we alleen op bestandsnaam.
     */
    private fun meta(docId: String): Map<String, LocalFile> {
        val (volume, rel) = relOf(docId) ?: return emptyMap()
        val out = HashMap<String, LocalFile>()
        val like = rel.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        try {
            cr.query(
                MediaStore.Audio.Media.getContentUri(volume),
                arrayOf(
                    MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
                    MediaStore.Audio.AudioColumns.TITLE, MediaStore.Audio.AudioColumns.ARTIST, MediaStore.Audio.AudioColumns.DURATION,
                ),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'",
                arrayOf(like),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: continue
                    val path = c.getString(1) ?: continue
                    out[(path + name).lowercase()] = LocalFile(name, c.getString(2), c.getString(3), c.getLong(4))
                }
            }
        } catch (e: Exception) {
            // Geen toestemming of geen mediabibliotheek: dan alleen bestandsnamen.
        }
        return out
    }

    private fun audioFiles(docs: List<Doc>, dirId: String, meta: Map<String, LocalFile>): List<LocalFile> {
        val rel = relOf(dirId)?.second ?: ""
        return docs.filter { !it.isDir && Store.isAudio(it.name) }
            .map { d -> meta[(rel + d.name).lowercase()]?.copy(name = d.name, docId = d.id) ?: LocalFile(d.name, docId = d.id) }
    }

    /** De muziekbestanden in één map, met tags. Voor de controle vlak voor het downloaden. */
    fun files(folderId: String): List<LocalFile> = audioFiles(children(folderId), folderId, meta(folderId))

    fun rootFiles(): List<LocalFile> = audioFiles(children(), rootId, meta(rootId))


    fun readText(docId: String): String? =
        cr.openInputStream(uri(docId))?.use { String(it.readBytes(), Charsets.UTF_8) }

    /** Alle mappen in de hoofdmap, met wat erin staat. Losse nummers in de hoofdmap zelf tellen als aparte groep. */
    fun scan(log: (String) -> Unit = {}): Pair<List<LocalFolder>, Int> {
        val top = children()
        val meta = meta(rootId)
        log("  tags uit de mediabibliotheek: ${meta.size} nummers" + if (meta.isEmpty()) " (geen toestemming? dan alleen bestandsnamen)" else "")
        val looseInRoot = top.count { !it.isDir && Store.isAudio(it.name) }
        val folders = top.filter { it.isDir && !it.name.startsWith(".") }.map { dir ->
            val files = children(dir.id)
            val audio = files.filter { !it.isDir && Store.isAudio(it.name) }
            val others = files.filter { !it.isDir && !Store.isAudio(it.name) }.map { it.name }
            fun read(d: Doc, parse: (String) -> Snapshot?): Snapshot? = try {
                val text = readText(d.id)
                if (text == null) { log("  ${dir.name}/${d.name}: kon niet openen"); null }
                else parse(text).also { if (it == null) log("  ${dir.name}/${d.name}: onleesbaar (${text.length} tekens)") }
            } catch (e: Throwable) {
                log("  ${dir.name}/${d.name}: lezen mislukt: $e")
                null
            }
            val sidecar = files.filter { Store.isSidecar(it.name) }.sortedBy { it.name.startsWith(".") }
                .firstNotNullOfOrNull { read(it, Store::parseSidecar) }
            val spotdl = if (sidecar == null) {
                files.firstOrNull { it.name.endsWith(".spotdl", ignoreCase = true) }?.let { read(it, Store::parseSpotdl) }
            } else {
                null
            }
            val snap = sidecar ?: spotdl
            log(
                "  ${dir.name}: ${audio.size} nummers, " + when {
                    sidecar != null -> "gekoppeld via Vibes Sync-bestand"
                    spotdl?.link != null -> "gekoppeld via spotDL-bestand"
                    spotdl != null -> "spotDL-bestand zonder Spotify-link"
                    else -> "geen sync-bestand" + if (others.isNotEmpty()) " (wel: ${others.take(5).joinToString()})" else ""
                },
            )
            LocalFolder(dir.name, dir.id, snap, audioFiles(files, dir.id, meta))
        }.sortedBy { it.name.lowercase() }
        return folders to looseInRoot
    }

    /** Zoekt de map op (hoofdletters maken niet uit) of maakt hem aan. */
    fun folder(name: String): String {
        children().firstOrNull { it.isDir && it.name.equals(name, ignoreCase = true) }?.let { return it.id }
        val made = DocumentsContract.createDocument(cr, uri(rootId), Document.MIME_TYPE_DIR, name)
            ?: error("kon map '$name' niet maken")
        return DocumentsContract.getDocumentId(made)
    }

    /**
     * Zet een bestand in de map. Eerst als .part, pas na het kopiëren krijgt het de echte naam.
     * Bestaat de naam al, dan gebeurt er niets. Bij een fout ruimen we alleen ons eigen halve bestand op.
     */
    fun putFile(folderId: String, name: String, src: File, replace: LocalFile? = null): Boolean {
        if (children(folderId).any { it.name.equals(name, ignoreCase = true) && it.id != replace?.docId }) return false
        val part = DocumentsContract.createDocument(cr, uri(folderId), "application/octet-stream", "$name.part")
            ?: error("kon niet schrijven in de map")
        try {
            cr.openOutputStream(part)!!.use { out -> src.inputStream().use { it.copyTo(out) } }
            // Alleen als je zelf een andere versie koos: pas nu het nieuwe bestand er helemaal staat, gaat het oude weg.
            replace?.docId?.let { DocumentsContract.deleteDocument(cr, uri(it)) }
            DocumentsContract.renameDocument(cr, part, name) ?: error("hernoemen mislukt")
            return true
        } catch (e: Throwable) {
            runCatching { DocumentsContract.deleteDocument(cr, part) }
            throw e
        }
    }

    /** Alleen de tag aan het begin (titel, hoes, songtekst), zonder het hele bestand te lezen. */
    fun readTag(docId: String): ByteArray? = runCatching {
        cr.openInputStream(uri(docId))?.use { input ->
            val head = ByteArray(10)
            if (input.readNBytesCompat(head) < 10) return@use head
            val len = Id3.tagLength(head)
            if (len <= 10) return@use head
            val rest = ByteArray(len - 10)
            val n = input.readNBytesCompat(rest)
            head + rest.copyOf(n)
        }
    }.getOrNull()

    private fun java.io.InputStream.readNBytesCompat(buf: ByteArray): Int {
        var off = 0
        while (off < buf.size) {
            val r = read(buf, off, buf.size - off)
            if (r <= 0) break
            off += r
        }
        return off
    }

    fun readBytes(docId: String): ByteArray? = runCatching { cr.openInputStream(uri(docId))?.use { it.readBytes() } }.getOrNull()

    /**
     * Schrijft een bestand op dezelfde plek opnieuw (voor de songtekst). Zo blijft het hetzelfde nummer
     * voor Vibes MP3 en de mediabibliotheek. Gaat het schrijven mis, dan zetten we het origineel terug.
     */
    fun overwrite(docId: String, bytes: ByteArray, original: ByteArray) {
        try {
            cr.openOutputStream(uri(docId), "wt")!!.use { it.write(bytes) }
        } catch (e: Throwable) {
            runCatching { cr.openOutputStream(uri(docId), "wt")!!.use { it.write(original) } }
            throw e
        }
    }

    /**
     * Ruimt ".mp3.part"-bestanden op: die maakt alleen Vibes Sync tijdens het opslaan, dus een
     * restje betekent een afgebroken download (bijvoorbeeld omdat de app werd afgesloten).
     */
    fun cleanParts(folderId: String): Int {
        var n = 0
        children(folderId).filter { !it.isDir && it.name.endsWith(".mp3.part", ignoreCase = true) }.forEach {
            if (runCatching { DocumentsContract.deleteDocument(cr, uri(it.id)) }.getOrDefault(false)) n++
        }
        return n
    }

    fun readSidecar(folderId: String): String? =
        children(folderId).firstOrNull { it.name == Store.SIDECAR }?.let { readText(it.id) }

    // ---- Prullenbak: weggehaalde nummers blijven hier 30 dagen, onzichtbaar voor muziekspelers ----

    private fun trashId(): String {
        val trash = children().firstOrNull { it.isDir && it.name == TRASH }?.id
            ?: DocumentsContract.getDocumentId(
                DocumentsContract.createDocument(cr, uri(rootId), Document.MIME_TYPE_DIR, TRASH) ?: error("kon prullenbak niet maken"),
            )
        // ".nomedia": Android's mediabibliotheek (en dus Vibes MP3) kijkt hier niet in.
        if (children(trash).none { it.name == ".nomedia" }) {
            runCatching { DocumentsContract.createDocument(cr, uri(trash), "application/octet-stream", ".nomedia") }
        }
        return trash
    }

    /** Verplaatst een bestand naar de prullenbak; geeft het id daar terug, of null als het niet lukte (dan blijft het staan). */
    fun moveToTrash(folderId: String, file: LocalFile): String? = runCatching {
        val trash = trashId()
        val moved = DocumentsContract.moveDocument(cr, uri(file.docId!!), uri(folderId), uri(trash)) ?: return@runCatching null
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date())
        val renamed = DocumentsContract.renameDocument(cr, moved, "$stamp ${file.name}") ?: moved
        DocumentsContract.getDocumentId(renamed)
    }.getOrNull()

    /** Zet een bestand uit de prullenbak terug in de map, onder de oude naam. */
    fun restore(trashDocId: String, folderId: String, name: String): Boolean = runCatching {
        val trash = trashId()
        val back = DocumentsContract.moveDocument(cr, uri(trashDocId), uri(trash), uri(folderId)) ?: return@runCatching false
        DocumentsContract.renameDocument(cr, back, name)
        true
    }.getOrDefault(false)

    /** Gooit wat langer dan [days] dagen in de prullenbak ligt echt weg. */
    fun purgeTrash(days: Int = 30): Int {
        val trash = children().firstOrNull { it.isDir && it.name == TRASH }?.id ?: return 0
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
        val limit = System.currentTimeMillis() - days * 24L * 60 * 60 * 1000
        var n = 0
        children(trash).filter { !it.isDir && it.name != ".nomedia" }.forEach { d ->
            val date = runCatching { fmt.parse(d.name.take(10)) }.getOrNull() ?: return@forEach
            if (date.time < limit && runCatching { DocumentsContract.deleteDocument(cr, uri(d.id)) }.getOrDefault(false)) n++
        }
        return n
    }

    /** Schrijft ons eigen sync-bestand. Alleen dit bestand wordt ooit overschreven. */
    fun putSidecar(folderId: String, json: String) {
        val existing = children(folderId).firstOrNull { it.name == Store.SIDECAR }
        val uri = existing?.let { uri(it.id) }
            ?: DocumentsContract.createDocument(cr, uri(folderId), "application/json", Store.SIDECAR)
            ?: error("kon sync-bestand niet maken")
        cr.openOutputStream(uri, "wt")!!.use { it.write(json.toByteArray()) }
    }

    companion object {
        const val TRASH = ".vibes-sync-prullenbak"
    }

    /** Leesbare naam van de hoofdmap, zoals "Music". */
    fun label(): String {
        val id = rootId.substringAfter(':', "")
        return if (id.isEmpty()) "Interne opslag" else id
    }
}
