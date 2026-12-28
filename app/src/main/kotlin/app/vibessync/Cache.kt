package app.vibessync

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * De laatste stand op de telefoon bewaren, zodat de app bij het openen meteen iets laat zien.
 * Daarna wordt altijd op de achtergrond opnieuw gekeken; downloaden en opruimen gebeurt pas op die
 * verse stand, nooit op wat hier bewaard is.
 */
object Cache {
    /** De mappen en hun status zoals bij de vorige keer openen. */
    data class State(val folders: List<LocalFolder>, val looseInRoot: Int, val live: Map<String, Live>, val savedAt: Long)

    // ---- Mappen en status ----

    fun stateJson(root: String, folders: List<LocalFolder>, loose: Int, live: Map<String, Live>): String = JSONObject()
        .put("version", 1)
        .put("root", root)
        .put("savedAt", System.currentTimeMillis())
        .put("loose", loose)
        .put("folders", JSONArray(folders.map(::folderJson)))
        .put("live", JSONObject().also { o ->
            live.forEach { (k, v) ->
                o.put(k, JSONObject().put("total", v.total).put("missing", v.missing).put("capped", v.capped)
                    .put("name", v.name ?: JSONObject.NULL).put("cover", v.cover ?: JSONObject.NULL).put("hidden", v.hidden))
            }
        })
        .toString()

    /** Null als het bestand onleesbaar is of bij een andere hoofdmap hoort. */
    fun parseState(json: String, root: String): State? = runCatching {
        val o = JSONObject(json)
        if (o.optInt("version") != 1 || o.optString("root") != root) return null
        val folders = o.getJSONArray("folders").let { a -> (0 until a.length()).map { parseFolder(a.getJSONObject(it)) } }
        val live = HashMap<String, Live>()
        o.optJSONObject("live")?.let { l ->
            l.keys().forEach { k ->
                l.getJSONObject(k).let {
                    live[k] = Live(it.getInt("total"), it.getInt("missing"), it.getBoolean("capped"), it.str("name"), it.str("cover"), it.optBoolean("hidden"))
                }
            }
        }
        State(folders, o.optInt("loose"), live, o.optLong("savedAt"))
    }.getOrNull()

    private fun folderJson(f: LocalFolder) = JSONObject()
        .put("name", f.name)
        .put("docId", f.docId)
        .put("snapshot", f.snapshot?.let(::snapshotJson) ?: JSONObject.NULL)
        .put("files", JSONArray(f.files.map {
            JSONObject().put("name", it.name).put("title", it.title ?: JSONObject.NULL).put("artist", it.artist ?: JSONObject.NULL)
                .put("durationMs", it.durationMs).put("docId", it.docId ?: JSONObject.NULL)
        }))

    private fun parseFolder(o: JSONObject): LocalFolder {
        val files = o.getJSONArray("files").let { a ->
            (0 until a.length()).map { a.getJSONObject(it) }.map {
                LocalFile(it.getString("name"), it.str("title"), it.str("artist"), it.optLong("durationMs"), it.str("docId"))
            }
        }
        return LocalFolder(o.getString("name"), o.getString("docId"), o.optJSONObject("snapshot")?.let(::parseSnapshot), files)
    }

    private fun snapshotJson(s: Snapshot) = JSONObject()
        .put("link", s.link?.let { Sync.linkArg(it) } ?: JSONObject.NULL)
        .put("name", s.name)
        .put("origin", s.origin.name)
        .put("cover", s.cover ?: JSONObject.NULL)
        .put("auto", s.auto)
        .put("tracks", JSONArray(s.tracks.map {
            JSONObject().put("id", it.id).put("title", it.title).put("artist", it.artist).put("cover", it.cover ?: JSONObject.NULL)
        }))
        .put("picks", JSONObject().also { pk -> s.picks.forEach { (id, h) -> pk.put(id, hitJson(h)) } })

    private fun parseSnapshot(o: JSONObject): Snapshot {
        val tracks = o.getJSONArray("tracks").let { a ->
            (0 until a.length()).map { a.getJSONObject(it) }.map { LocalTrack(it.getString("id"), it.getString("title"), it.getString("artist"), it.str("cover")) }
        }
        val picks = HashMap<String, YtHit>()
        o.optJSONObject("picks")?.let { pk -> pk.keys().forEach { k -> picks[k] = parseHit(pk.getJSONObject(k)) } }
        return Snapshot(
            o.str("link")?.let(Sync::parseLinkArg), o.getString("name"), tracks, Origin.valueOf(o.getString("origin")),
            o.str("cover"), picks, o.optBoolean("auto"),
        )
    }

    private fun hitJson(h: YtHit) = JSONObject().put("videoId", h.videoId).put("title", h.title).put("artist", h.artist)
        .put("album", h.album ?: JSONObject.NULL).put("durationMs", h.durationMs).put("thumb", h.thumb ?: JSONObject.NULL)

    private fun parseHit(o: JSONObject) =
        YtHit(o.getString("videoId"), o.getString("title"), o.getString("artist"), o.str("album"), o.optLong("durationMs"), o.str("thumb"))

    // ---- Spotify-lijsten ----

    fun listJson(p: SpPlaylist): String = JSONObject()
        .put("savedAt", System.currentTimeMillis())
        .put("id", p.id).put("name", p.name).put("cover", p.cover ?: JSONObject.NULL)
        .put("kind", p.kind.name).put("subtitle", p.subtitle)
        .put("tracks", JSONArray(p.tracks.map {
            JSONObject().put("title", it.title).put("artist", it.artist).put("durationMs", it.durationMs).put("uri", it.uri)
        }))
        .toString()

    /** De lijst en wanneer hij is opgehaald. */
    fun parseList(json: String): Pair<Long, SpPlaylist>? = runCatching {
        val o = JSONObject(json)
        val tracks = o.getJSONArray("tracks").let { a ->
            (0 until a.length()).map { a.getJSONObject(it) }.map { SpTrack(it.getString("title"), it.getString("artist"), it.getLong("durationMs"), it.getString("uri")) }
        }
        o.getLong("savedAt") to SpPlaylist(o.getString("id"), o.getString("name"), o.str("cover"), tracks, Kind.valueOf(o.getString("kind")), o.optString("subtitle"))
    }.getOrNull()

    private fun JSONObject.str(key: String): String? = if (isNull(key)) null else optString(key).ifEmpty { null }

    // ---- Bestanden ----

    private val lock = Any()

    private fun stateFile(ctx: Context) = File(ctx.filesDir, "laatste-stand.json")
    private fun listFile(ctx: Context, id: String) = File(File(ctx.filesDir, "lijsten"), id.filter { it.isLetterOrDigit() } + ".json")

    fun saveState(ctx: Context, root: String, folders: List<LocalFolder>, loose: Int, live: Map<String, Live>) =
        write(stateFile(ctx), stateJson(root, folders, loose, live))

    fun loadState(ctx: Context, root: String): State? = read(stateFile(ctx))?.let { parseState(it, root) }

    fun saveList(ctx: Context, p: SpPlaylist) = write(listFile(ctx, p.id), listJson(p))

    fun loadList(ctx: Context, id: String): Pair<Long, SpPlaylist>? = read(listFile(ctx, id))?.let(::parseList)

    fun clearState(ctx: Context) = synchronized(lock) { stateFile(ctx).delete() }

    /**
     * Bewaarde Spotify-lijsten opruimen die bij geen map meer horen (bijvoorbeeld een met de hand
     * weggehaalde map) en al een maand niet geopend zijn. Lijsten van gekoppelde mappen blijven.
     */
    fun pruneLists(ctx: Context, keep: Set<String>, maxAgeDays: Int = 30) = synchronized(lock) {
        val limit = System.currentTimeMillis() - maxAgeDays * 24L * 60 * 60 * 1000
        val keepNames = keep.map { id -> id.filter { it.isLetterOrDigit() } + ".json" }.toSet()
        File(ctx.filesDir, "lijsten").listFiles()?.forEach { f ->
            if (f.name !in keepNames && f.lastModified() < limit) f.delete()
        }
    }

    /** Eerst naar een tijdelijk bestand, dan hernoemen: nooit een half bestand als de app wordt afgesloten. */
    private fun write(f: File, text: String) = synchronized(lock) {
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }
    }

    private fun read(f: File): String? = synchronized(lock) { runCatching { f.takeIf { it.exists() }?.readText() }.getOrNull() }
}

/** Hoesjes: in het geheugen voor dit scherm, en op de telefoon zodat ze bij de volgende start meteen klaarstaan. */
object Covers {
    private val mem = object : android.util.LruCache<String, ImageBitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    fun cached(url: String?): ImageBitmap? = url?.let { mem.get(it) }

    /** Alleen buiten de hoofdthread aanroepen. */
    fun load(ctx: Context, url: String): ImageBitmap? {
        mem.get(url)?.let { return it }
        val dir = File(ctx.cacheDir, "hoesjes")
        val f = File(dir, sha1(url))
        val bytes = if (f.exists()) f.readBytes().also { f.setLastModified(System.currentTimeMillis()) }
        else runCatching { Http.bytes(url) }.getOrNull()?.also { b ->
            dir.mkdirs()
            runCatching { f.writeBytes(b) }
        } ?: return null
        // Verkleind inlezen: een hoesje van 640 px is te groot voor een plaatje van 52 dp.
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 300) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        return bmp.asImageBitmap().also { mem.put(url, it) }
    }

    /** Niet meer dan 400 hoesjes bewaren; de langst niet gebruikte gaan eerst weg. */
    fun prune(ctx: Context) {
        val files = File(ctx.cacheDir, "hoesjes").listFiles() ?: return
        if (files.size <= 400) return
        files.sortedBy { it.lastModified() }.take(files.size - 400).forEach { it.delete() }
    }

    private fun sha1(s: String) = java.security.MessageDigest.getInstance("SHA-1").digest(s.toByteArray())
        .joinToString("") { "%02x".format(it) }
}
