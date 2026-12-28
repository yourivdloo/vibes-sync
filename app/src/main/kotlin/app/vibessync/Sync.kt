package app.vibessync

import android.content.Context
import android.net.Uri
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

enum class Step { IDLE, WAITING, SEARCHING, DOWNLOADING, SAVING, DONE, EXISTS, NOT_FOUND, FAILED }

val Step.busy get() = this == Step.WAITING || this == Step.SEARCHING || this == Step.DOWNLOADING || this == Step.SAVING

data class Row(
    val track: SpTrack,
    val step: Step = Step.IDLE,
    val progress: Float = 0f,
    val pick: YtHit? = null,
    val score: Double = 0.0,
    val note: String = "",
)

/**
 * Hoe een gekoppelde map er nu voor staat ten opzichte van Spotify, met naam en hoes zoals Spotify
 * ze nu heeft. [hidden]: Spotify laat de playlist niet meer zien (privé of verwijderd).
 */
data class Live(
    val total: Int,
    val missing: Int,
    val capped: Boolean,
    val name: String? = null,
    val cover: String? = null,
    val hidden: Boolean = false,
)

/** Een reeks downloads, voor de melding met voortgang. */
data class Batch(
    val name: String,
    val total: Int,
    val finished: Int = 0,
    val done: Int = 0,
    val notFound: Int = 0,
    val failed: Int = 0,
    val current: String? = null,
    val progress: Float = 0f,
    val over: Boolean = false,
    val stopped: Boolean = false,
    /** Wanneer de reeks begon: alles wat sindsdien binnenkwam hoort bij de melding. */
    val started: Long = System.currentTimeMillis(),
    /** De lijsten waar deze reeks in downloadt, om vanuit de melding te openen. */
    val links: Set<SpLink> = emptySet(),
)

/** Een nummer dat net is gedownload, om na het tikken op de melding te tonen. */
data class Fresh(val listId: String, val uri: String, val at: Long)

/** Een andere versie kiezen voor één nummer. */
data class Swap(
    val track: SpTrack,
    /** Het bestand dat er nu staat; dat wordt vervangen als je een andere versie kiest. */
    val inFolder: LocalFile?,
    /** De YouTube-versie die nu gebruikt is of wordt, als we die weten. */
    val current: String?,
    /** Die versie zelf, zodat hij ook bovenaan staat als hij niet tussen de zoekresultaten zit. */
    val currentHit: YtHit?,
    val query: String,
    val hits: List<YtHit> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
)

/** Wat er net is weggehaald (in de prullenbak), om terug te kunnen zetten. */
data class Undo(val listId: String, val folderId: String, val items: List<Pair<String, String>>)

/** Een Spotify-lijst die je bekijkt voordat er iets gebeurt. */
data class Preview(
    val list: SpPlaylist,
    val diff: Diff,
    val rows: List<Row>,
    /** Zelf gekozen map (naam), [Store.NEW_FOLDER] voor een nieuwe map, of null voor de automatische keuze. */
    val chosen: String? = null,
    /** De schakelaar "elke nacht" zoals je hem net zette, al voordat het opslaan klaar is. */
    val auto: Boolean? = null,
    /** De Spotify-lijst van de vorige keer; de verse wordt nog opgehaald. Dan nog niets downloaden of opruimen. */
    val stale: Boolean = false,
    /** Ophalen lukte niet (geen internet, of niet meer openbaar): kort waarom. Opnieuw proberen = naar beneden trekken. */
    val failed: String? = null,
)

data class LyricsRun(
    val listId: String,
    val total: Int = 0,
    val checked: Int = 0,
    val known: Boolean = false,
    val searching: Int = 0,
    /** Hoeveel nummers nu een songtekst hebben. */
    val has: Int = 0,
    val missing: List<String> = emptyList(),
    val added: Int = 0,
    val over: Boolean = false,
)

data class SyncUi(
    val tool: String = "yt-dlp klaarzetten…",
    val toolReady: Boolean = false,
    val rootLabel: String? = null,
    val scanning: Boolean = false,
    val folders: List<LocalFolder> = emptyList(),
    val looseInRoot: Int = 0,
    val live: Map<String, Live> = emptyMap(),
    val checking: Set<String> = emptySet(),
    val preview: Preview? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val batch: Batch? = null,
    val wifiOnly: Boolean = true,
    val nightly: Boolean = false,
    /** Wat de nachtelijke ronde de laatste keer deed, bijvoorbeeld "vannacht 03:12 · 3 nieuwe nummers". */
    val lastNightly: String? = null,
    val swap: Swap? = null,
    /** Bezig met verversen na naar beneden trekken in een playlist. */
    val refreshing: Boolean = false,
    /** Net weggehaalde nummers, om terug te kunnen zetten. */
    val undo: Undo? = null,
    /** Wat er de afgelopen dagen gedownload is (per lijst en nummer). */
    val fresh: List<Fresh> = emptyList(),
    /** Geopend via een melding: wat sinds dit moment binnenkwam, staat als "Net binnen" bovenaan. */
    val freshSince: Long? = null,
    /** Wat er nu voorbeluisterd wordt (of geladen). */
    val listen: Listen? = null,
    /** De mappen komen nog van de vorige keer; de app leest ze op de achtergrond opnieuw. */
    val cached: Boolean = false,
    /** Android mag de app op de achtergrond starten (nodig voor elke nacht bijwerken). */
    val backgroundAllowed: Boolean = true,
    val lyrics: Map<String, LyricsRun> = emptyMap(),
    val log: List<String> = emptyList(),
)

/**
 * Spotify-lijsten naar mappen in je hoofdmap. Kijkt eerst wat er al staat, downloadt alleen wat
 * ontbreekt en overschrijft of verwijdert nooit iets (behalve het eigen sync-bestand).
 */
class Sync(private val ctx: Context) {
    // Gaat er onverwacht iets mis in het achtergrondwerk, dan komt het in de log in plaats van dat de app crasht.
    private val guard = CoroutineExceptionHandler { _, e -> log("onverwachte fout: ${e.stackTraceToString().take(3000)}") }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + guard)
    private val _ui = MutableStateFlow(SyncUi())
    val ui: StateFlow<SyncUi> = _ui
    private val ready = CompletableDeferred<Boolean>()
    private val work = File(ctx.cacheDir, "work")
    private val prefs = ctx.getSharedPreferences("sync", Context.MODE_PRIVATE)
    private var tree: Tree? = null
    // Wordt vanuit meerdere achtergrondtaken tegelijk gelezen en geschreven.
    private val spotifyCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, SpPlaylist>>()

    private class Task(
        val list: SpPlaylist,
        val track: SpTrack,
        val folderId: String,
        val folderName: String,
        /** Eerder of nu zelf gekozen versies; die gaan voor de automatische keuze. */
        val picks: Map<String, YtHit>,
        val forced: YtHit? = null,
        val replace: LocalFile? = null,
    )
    private val jobs = Channel<Task>(Channel.UNLIMITED)
    private val pending = AtomicInteger(0)
    // Eén download tegelijk, ook als de nachtelijke ronde en een handmatige reeks samenvallen.
    private val downloadLock = Mutex()
    // Instellingen één voor één opslaan, in de volgorde waarin je tikt.
    private val settingsLock = Mutex()
    private var scanJob: Job? = null
    @Volatile private var stopping = false
    @Volatile private var currentProcess: String? = null

    init {
        log("Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}), ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
        App.lastCrash(ctx)?.let { log("vorige crash:\n$it") }
        // Wat er 's nachts gebeurde: die regels staan op de telefoon, want de app is sindsdien afgesloten.
        NightLog.read(ctx).takeLast(80).takeIf { it.isNotEmpty() }?.let { lines ->
            log("── nachtlog (laatste regels) ──")
            lines.forEach(::log)
            log("── einde nachtlog ──")
        }
        prefs.getString("root", null)?.let { s ->
            val uri = Uri.parse(s)
            val allowed = ctx.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
            if (allowed) tree = Tree(ctx, uri) else log("toegang tot de hoofdmap is verlopen, kies hem opnieuw")
        }
        tree?.let { t -> _ui.update { it.copy(rootLabel = t.label()) } }
        _ui.update {
            it.copy(
                wifiOnly = prefs.getBoolean("wifiOnly", true),
                nightly = prefs.getBoolean("nightly", false),
                lastNightly = prefs.getString("lastNightly", null),
                fresh = loadFresh(),
            )
        }
        // Restjes van een vorige keer (app afgesloten tijdens downloaden) staan alleen in onze eigen cache.
        work.deleteRecursively()
        scope.launch { prepare() }
        scope.launch {
            val on = prefs.getBoolean("nightly", false)
            AutoSync.schedule(ctx, on)
            if (on) log("elke nacht: ${AutoSync.plannedState(ctx)}; ${AutoSync.backgroundState(ctx)}")
        }
        checkBackground()
        scope.launch { Covers.prune(ctx) }
        scope.launch {
            for (task in jobs) {
                val step = if (stopping) {
                    setRow(task.list.id, task.track.uri) { it.copy(step = Step.IDLE, note = "gestopt") }
                    Step.IDLE
                } else {
                    _ui.update { it.copy(batch = it.batch?.copy(current = task.track.title, progress = 0f)) }
                    downloadLock.withLock { runOne(task) }
                }
                _ui.update { s ->
                    s.copy(batch = s.batch?.let { b ->
                        b.copy(
                            finished = b.finished + 1,
                            done = b.done + if (step == Step.DONE || step == Step.EXISTS) 1 else 0,
                            notFound = b.notFound + if (step == Step.NOT_FOUND) 1 else 0,
                            failed = b.failed + if (step == Step.FAILED) 1 else 0,
                        )
                    })
                }
                if (pending.decrementAndGet() == 0) {
                    _ui.update { s -> s.copy(batch = s.batch?.copy(over = true, current = null, stopped = stopping)) }
                    stopping = false
                    rescan(checkSpotify = false)
                }
            }
        }
        // Eerst meteen de stand van de vorige keer tonen, daarna altijd opnieuw kijken.
        scope.launch {
            tree?.let { t ->
                Cache.loadState(ctx, t.root.toString())?.let { st ->
                    _ui.update { s ->
                        if (s.folders.isNotEmpty()) s
                        else s.copy(folders = st.folders, looseInRoot = st.looseInRoot, live = st.live, cached = true)
                    }
                    log("vorige stand getoond (${st.folders.size} mappen), nu opnieuw kijken")
                }
            }
            rescan()
        }
    }

    // ---- Bewaren voor de volgende start ----

    private var saveJob: Job? = null

    /** Bewaart de stand even later, zodat een reeks updates één keer schrijft. */
    private fun saveSoon() {
        val t = tree ?: return
        saveJob?.cancel()
        saveJob = scope.launch {
            kotlinx.coroutines.delay(1_000)
            val s = _ui.value
            if (!s.cached) Cache.saveState(ctx, t.root.toString(), s.folders, s.looseInRoot, s.live)
        }
    }

    /**
     * Downloaden, opruimen en koppelen alleen op de verse stand: niet op mappen of een Spotify-lijst
     * van de vorige keer. Meestal is dat binnen een paar seconden zo.
     */
    private fun settled(): Boolean {
        val s = _ui.value
        if (!s.cached && s.preview?.stale != true) return true
        toast("Even wachten, de app kijkt nog wat er nieuw is")
        return false
    }

    // Tijdens de nachtronde gaat alles ook naar de nachtlog op de telefoon.
    @Volatile private var nightActive = false

    private fun log(line: String) {
        val clean = line.trimEnd()
        if (clean.isEmpty()) return
        if (nightActive) NightLog.append(ctx, clean)
        _ui.update { it.copy(log = (it.log + clean).takeLast(400)) }
    }

    /** Opnieuw kijken of Android de app op de achtergrond laat starten (na terugkomen uit de instellingen). */
    fun checkBackground() {
        _ui.update { it.copy(backgroundAllowed = AutoSync.backgroundAllowed(ctx)) }
    }

    /**
     * Terug in de app: de mappen opnieuw lezen, want er kan intussen iets veranderd zijn (bijvoorbeeld
     * een map met de hand weggehaald). Spotify wordt alleen opnieuw gevraagd als dat al even geleden is.
     */
    fun onReturn() {
        checkBackground()
        if (tree == null || lastScan == 0L || _ui.value.scanning || System.currentTimeMillis() - lastScan < 15_000) return
        rescan(checkSpotify = false, maxAgeMs = 10 * 60_000)
    }

    @Volatile private var lastScan = 0L

    // ---- Voorbeluisteren ----

    private val snippet by lazy { SnippetPlayer(ctx) }
    // Streamlinks blijven een paar uur geldig; zo is nog eens luisteren meteen raak.
    private val streams = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Source>>()
    private var listenJob: Job? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Een versie van YouTube Music (in "Andere versie"). */
    fun listenHit(hit: YtHit) = listen("yt:${hit.videoId}") { stream(hit.videoId) }

    /** Het bestand dat nu in de map staat. */
    fun listenFile(file: LocalFile) {
        val t = tree ?: return
        val id = file.docId ?: return
        listen("file:$id") { Source(t.uri(id), emptyMap(), Snippet.startMs(emptyList(), file.durationMs)) }
    }

    /** Een nummer uit de lijst: het bestand in de map als dat er is, anders de (gekozen of beste) versie op YouTube Music. */
    fun listenTrack(track: SpTrack) {
        val folder = _ui.value.preview?.diff?.target?.folder
        val key = "track:${track.uri}"
        listen(key) {
            val file = folder?.let { Store.fileFor(it, track) }
            val t = tree
            if (file?.docId != null && t != null) {
                alias(key, "file:${file.docId}")
                val ms = file.durationMs.takeIf { it > 0 } ?: track.durationMs
                Source(t.uri(file.docId), emptyMap(), Snippet.startMs(emptyList(), ms))
            } else {
                val hit = folder?.snapshot?.picks?.get(Store.trackId(track.uri))
                    ?: suggestion(track)
                    ?: YtMusic.search(Matcher.query(track)).firstOrNull()
                    ?: error("niet gevonden op YouTube Music")
                alias(key, "yt:${hit.videoId}")
                stream(hit.videoId)
            }
        }
    }

    /** Onthoudt wat er bij [key] eigenlijk speelt (zie [Listen.also]). */
    private fun alias(key: String, other: String) = _ui.update { s ->
        s.copy(listen = s.listen?.takeIf { it.key == key }?.let { it.copy(also = it.also + other) } ?: s.listen)
    }

    // Per nummer de versie die de app zelf kiest. Zo is wat je bij ▶ hoort, wat in "Andere versie"
    // gemarkeerd staat en wat er gedownload wordt steeds dezelfde.
    private val suggested = java.util.concurrent.ConcurrentHashMap<String, YtHit>()

    /** De versie die de app voor dit nummer kiest (eerder bepaald of nu gezocht), of null als niets goed genoeg is. */
    private fun suggestion(track: SpTrack): YtHit? {
        suggested[track.uri]?.let { return it }
        val hits = YtMusic.search(Matcher.query(track))
        return Matcher.best(track, hits)?.first?.also { remember(track, it) }
    }

    /** Onthoudt de keuze en toont hem in de rij ("YouTube Music: …"), ook voordat er gedownload is. */
    private fun remember(track: SpTrack, hit: YtHit) {
        suggested[track.uri] = hit
        _ui.update { s ->
            val p = s.preview ?: return@update s
            s.copy(preview = p.copy(rows = p.rows.map { if (it.track.uri == track.uri && it.pick == null) it.copy(pick = hit) else it }))
        }
    }

    /** Nog eens op hetzelfde tikken stopt; iets anders kiezen stopt het vorige. */
    private fun listen(key: String, source: suspend () -> Source) {
        if (_ui.value.listen?.plays(key) == true) {
            stopListening()
            return
        }
        listenJob?.cancel()
        // Wat er nog speelt, stopt meteen; niet pas als het nieuwe nummer klaar is om te spelen.
        mainHandler.post { snippet.stop() }
        _ui.update { it.copy(listen = Listen(key)) }
        val began = System.currentTimeMillis()
        listenJob = scope.launch {
            try {
                val src = source()
                withContext(Dispatchers.Main) {
                    if (_ui.value.listen?.key != key) return@withContext
                    snippet.play(
                        src,
                        onReady = {
                            log("voorbeluisteren: speelt na ${(System.currentTimeMillis() - began) / 100 / 10.0} s")
                            _ui.update { s -> s.copy(listen = s.listen?.takeIf { it.key == key }?.copy(loading = false) ?: s.listen) }
                        },
                        onEnd = { if (_ui.value.listen?.key == key) stopListening() },
                        onError = { e ->
                            log("voorbeluisteren mislukt: $e")
                            if (_ui.value.listen?.key == key) { stopListening(); toast("Afspelen lukt niet") }
                        },
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                log("voorbeluisteren mislukt: ${e.message}")
                if (_ui.value.listen?.key == key) {
                    _ui.update { it.copy(listen = null) }
                    toast("Voorbeluisteren lukt niet")
                }
            }
        }
    }

    fun stopListening() {
        listenJob?.cancel()
        if (_ui.value.listen != null) _ui.update { it.copy(listen = null) }
        mainHandler.post { snippet.stop() }
    }

    private fun toast(text: String) = mainHandler.post { android.widget.Toast.makeText(ctx, text, android.widget.Toast.LENGTH_SHORT).show() }

    /** Streamlink en het interessantste stuk van een YouTube-video, via yt-dlp. */
    // Links die nu worden opgehaald, zodat vooraf inladen en op ▶ tikken niet twee keer hetzelfde doen.
    private val inflight = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<Source>>()
    private var prefetchJob: Job? = null

    private suspend fun stream(videoId: String): Source {
        streams[videoId]?.takeIf { System.currentTimeMillis() - it.first < 60 * 60_000 }?.let { return it.second }
        // Loopt het ophalen al (bijvoorbeeld vooraf), dan daarop wachten. Stop je met wachten, dan gaat
        // het ophalen gewoon door en staat de link de volgende keer klaar.
        val job = inflight.computeIfAbsent(videoId) {
            scope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) { resolveStream(videoId) }
        }
        job.invokeOnCompletion { inflight.remove(videoId, job) }
        job.start()
        return job.await()
    }

    /**
     * Haalt alvast de links op van de bovenste versies in "Andere versie", één voor één, zodat ▶ daar
     * meteen speelt. Niet op mobiele data als "Alleen via wifi" aan staat.
     */
    private fun prefetch(hits: List<YtHit>) {
        prefetchJob?.cancel()
        if (_ui.value.wifiOnly && onMeteredNetwork()) return
        prefetchJob = scope.launch {
            for (h in hits.take(3)) {
                if (_ui.value.swap == null) break
                runCatching { stream(h.videoId) }
            }
        }
    }

    private suspend fun resolveStream(videoId: String): Source {
        if (!ready.await()) error("yt-dlp werkt niet")
        val began = System.currentTimeMillis()
        val (url, headers, start) = try {
            streamInfo(videoId, quick = true)
        } catch (e: Throwable) {
            log("voorbeluisteren $videoId: snelle manier lukte niet (${e.message?.lines()?.lastOrNull { it.isNotBlank() }}), nu de gewone")
            streamInfo(videoId, quick = false)
        }
        log("voorbeluisteren $videoId: klaar in ${(System.currentTimeMillis() - began) / 100 / 10.0} s, fragment vanaf ${time(start)}")
        return Source(Uri.parse(url), headers, start).also { streams[videoId] = System.currentTimeMillis() to it }
    }

    /**
     * Vraagt yt-dlp om de streamlink. [quick]: alleen yt-dlp's "visionos"-variant, die geen JavaScript
     * van YouTube hoeft door te rekenen. Dat rekenwerk kost op de telefoon het meeste tijd (zo'n 10 s).
     * Lukt dat niet, dan de gewone manier, met alle varianten die yt-dlp zelf kiest.
     */
    private fun streamInfo(videoId: String, quick: Boolean): Triple<String, Map<String, String>, Long> {
        val req = YoutubeDLRequest("https://music.youtube.com/watch?v=$videoId")
        req.addOption("-f", "bestaudio[ext=m4a]/bestaudio/best")
        req.addOption("-J")
        req.addOption("--no-playlist")
        if (quick) req.addOption("--extractor-args", "youtube:player_client=visionos")
        jsComponents(req)
        val res = YoutubeDL.getInstance().execute(req, "listen-$videoId-${System.nanoTime()}") { _, _, _ -> }
        return parseStream(res.out)
    }

    /**
     * Laat yt-dlp het stukje JavaScript voor YouTube zelf ophalen als het niet is meegeleverd, en geeft
     * yt-dlp een eigen werkmap. Zonder die map (zo staat de Android-versie standaard) haalt yt-dlp bij
     * elke aanroep YouTube's afspeelcode en dat JavaScript opnieuw op en lost hij YouTube's puzzel
     * opnieuw op; dat is op een telefoon het trage deel. Er komt geen muziek in deze map.
     */
    private fun jsComponents(req: YoutubeDLRequest) {
        if ((YoutubeDL.getInstance().version(ctx) ?: "") >= "2025.11.12") {
            req.addOption("--remote-components", "ejs:github")
        }
        req.addOption("--cache-dir", File(ctx.cacheDir, "yt-dlp").absolutePath)
    }

    // ---- Net binnen ----

    private fun loadFresh(): List<Fresh> = runCatching {
        val arr = org.json.JSONArray(prefs.getString("fresh", "[]"))
        val limit = System.currentTimeMillis() - FRESH_DAYS * 24 * 60 * 60 * 1000L
        (0 until arr.length()).map { arr.getJSONObject(it) }
            .map { Fresh(it.getString("list"), it.getString("uri"), it.getLong("at")) }
            .filter { it.at >= limit }
    }.getOrDefault(emptyList())

    private fun addFresh(listId: String, uri: String) {
        val limit = System.currentTimeMillis() - FRESH_DAYS * 24 * 60 * 60 * 1000L
        val next = _ui.updateAndGet { s ->
            s.copy(fresh = (s.fresh.filter { it.at >= limit } + Fresh(listId, uri, System.currentTimeMillis())).takeLast(500))
        }.fresh
        prefs.edit().putString("fresh", org.json.JSONArray(next.map {
            org.json.JSONObject().put("list", it.listId).put("uri", it.uri).put("at", it.at)
        }).toString()).apply()
    }

    /** Hoeveel nummers er sinds [since] binnenkwamen (alle lijsten samen). */
    fun freshCount(since: Long) = _ui.value.fresh.count { it.at >= since }

    /**
     * Getikt op een melding: toon wat er sinds [since] is binnengekomen. Gaat het om één lijst, dan
     * gaat die meteen open; bij meer lijsten het startscherm, waar die lijsten het aantal tonen.
     */
    fun openFresh(since: Long, links: List<SpLink>) {
        _ui.update { it.copy(freshSince = since, error = null) }
        val fresh = _ui.value.fresh.filter { it.at >= since }
        val withNew = links.filter { l -> fresh.any { it.listId == l.id } }.ifEmpty { links }
        log("melding geopend: ${fresh.size} net binnen in ${withNew.size} ${if (withNew.size == 1) "lijst" else "lijsten"}")
        val one = withNew.singleOrNull()
        when {
            one == null -> _ui.update { it.copy(preview = null) }
            _ui.value.preview?.list?.id == one.id || _ui.value.loading -> {}
            else -> open { one }
        }
    }

    private suspend fun prepare() {
        try {
            YoutubeDL.getInstance().init(ctx)
            FFmpeg.getInstance().init(ctx)
            log("yt-dlp meegeleverd: ${YoutubeDL.getInstance().version(ctx)}")
            _ui.update { it.copy(tool = "yt-dlp bijwerken…") }
            try {
                val status = YoutubeDL.getInstance().updateYoutubeDL(ctx, YoutubeDL.UpdateChannel.STABLE)
                log("bijwerken: $status")
            } catch (e: Throwable) {
                log("bijwerken mislukt, ik ga door met de meegeleverde versie: ${e.message}")
            }
            val v = YoutubeDL.getInstance().version(ctx) ?: "?"
            log("yt-dlp in gebruik: $v")
            _ui.update { it.copy(tool = "yt-dlp $v", toolReady = true) }
            ready.complete(true)
        } catch (e: Throwable) {
            log("yt-dlp starten mislukt: ${e.stackTraceToString().take(3000)}")
            _ui.update { it.copy(tool = "yt-dlp werkt niet: ${e.message}", error = "De downloader start niet. Zie Instellingen › Log.") }
            ready.complete(false)
        }
    }

    // ---- Hoofdmap ----

    fun setRoot(uri: Uri) {
        prefs.edit().putString("root", uri.toString()).apply()
        tree = Tree(ctx, uri)
        Cache.clearState(ctx)
        _ui.update { it.copy(rootLabel = tree?.label(), folders = emptyList(), live = emptyMap(), preview = null, cached = false) }
        rescan()
    }

    /** Leest de mappen opnieuw in en kijkt daarna per gekoppelde map wat er op Spotify veranderd is. */
    fun rescan(checkSpotify: Boolean = true, maxAgeMs: Long = 60_000) {
        val t = tree ?: return
        scanJob?.cancel()
        scanJob = scope.launch {
            _ui.update { it.copy(scanning = true) }
            try {
                settingsLock.withLock { flushPending(t) }
                runCatching { t.purgeTrash() }.getOrNull()?.takeIf { it > 0 }?.let { log("prullenbak: $it bestanden ouder dan 30 dagen verwijderd") }
                log("hoofdmap lezen: ${t.label()}")
                val (folders, loose) = t.scan(::log)
                lastScan = System.currentTimeMillis()
                log("hoofdmap: ${folders.size} mappen, ${folders.count { it.linked }} gekoppeld aan Spotify")
                // Mappen die er niet meer zijn (bijvoorbeeld met de hand weggehaald): hun bewaarde Spotify-lijst mag ook weg.
                val gone = _ui.value.folders.filter { old -> old.linked && folders.none { it.name == old.name } }
                gone.forEach { log("map '${it.name}' is er niet meer; de app vergeet hem") }
                Cache.pruneLists(ctx, keep = folders.mapNotNull { it.snapshot?.link?.id }.toSet())
                folders.forEach { it.present }
                val toCheck = if (checkSpotify) folders.filter { it.linked && it.snapshot?.link?.kind != Kind.TRACK } else emptyList()
                val wasCached = _ui.value.cached
                val names = folders.map { it.name }.toSet()
                _ui.update { s ->
                    s.copy(
                        scanning = false, folders = folders, looseInRoot = loose, cached = false,
                        // Status van mappen die er niet meer zijn niet blijven tonen.
                        live = s.live.filterKeys { it in names },
                        checking = s.checking + toCheck.map { it.name },
                        preview = s.preview?.let { refreshed(it, folders).copy(auto = it.auto) },
                    )
                }
                saveSoon()
                // Werd er nog met de vorige stand gewerkt: nu pas wat weg mag opruimen.
                if (wasCached) _ui.value.preview?.takeIf { !it.stale }?.let { autoRemove(it.list, it.diff) }
                if (checkSpotify) toCheck.forEach { checkLive(it) }
                else _ui.value.folders.filter { it.linked && it.snapshot?.link?.kind != Kind.TRACK }.forEach { f ->
                    // Al eerder gecontroleerd: opnieuw rekenen. Net gekoppeld: alsnog bij Spotify controleren.
                    val cached = cachedList(f, maxAgeMs)
                    if (cached != null) updateLive(f, cached) else checkLive(f)
                }
                homeLoose(folders)
            } catch (e: Throwable) {
                log("hoofdmap lezen mislukt: $e")
                _ui.update { it.copy(scanning = false, error = "Kan de hoofdmap niet lezen. Kies hem opnieuw.") }
            }
        }
    }

    /** De Spotify-lijst van deze map als we die in de afgelopen [maxAgeMs] hebben opgehaald; anders null. */
    private fun cachedList(f: LocalFolder, maxAgeMs: Long = 60_000) = f.snapshot?.link?.id?.let { id ->
        spotifyCache[id]?.takeIf { System.currentTimeMillis() - it.first < maxAgeMs }?.second
    }

    private fun updateLive(f: LocalFolder, p: SpPlaylist) {
        val d = Store.diff(p, _ui.value.folders)
        _ui.update { it.copy(live = it.live + (f.name to Live(p.tracks.size, d.missing.size, p.maybeCapped, p.name, p.cover))) }
        saveSoon()
        homeLyrics(f, p)
    }

    /**
     * Net een verse lijst opgehaald (in de playlist zelf): ook het startscherm bijwerken, zodat je daar
     * na "Terug" hetzelfde ziet als in de playlist.
     */
    private fun liveFromList(p: SpPlaylist) {
        if (p.kind == Kind.TRACK) return
        _ui.value.folders.filter { it.snapshot?.link?.id == p.id }.forEach { updateLive(it, p) }
    }

    /** Spotify laat deze lijst niet meer zien: op het startscherm melden in plaats van de oude stand te tonen. */
    private fun markHidden(id: String) {
        val names = _ui.value.folders.filter { it.snapshot?.link?.id == id }.map { it.name }
        if (names.isEmpty()) return
        _ui.update { s ->
            s.copy(live = s.live + names.associateWith { n ->
                s.live[n]?.copy(hidden = true) ?: s.folders.first { it.name == n }.let { f -> Live(f.total, f.total - f.present, false, hidden = true) }
            })
        }
        saveSoon()
    }

    private fun checkLive(f: LocalFolder) {
        val link = f.snapshot?.link ?: return
        _ui.update { it.copy(checking = it.checking + f.name) }
        try {
            updateLive(f, spotify(link, maxAgeMs = 60_000))
        } catch (e: NotPublic) {
            log("controleren '${f.name}': Spotify laat deze playlist niet meer zien (privé of verwijderd)")
            markHidden(link.id)
        } catch (e: Throwable) {
            log("controleren '${f.name}' mislukt: ${e.message}")
        } finally {
            _ui.update { it.copy(checking = it.checking - f.name) }
        }
    }

    private fun spotify(link: SpLink, maxAgeMs: Long): SpPlaylist {
        spotifyCache[link.id]?.let { (at, p) -> if (System.currentTimeMillis() - at < maxAgeMs) return p }
        return Spotify.fetch(link).also {
            spotifyCache[link.id] = System.currentTimeMillis() to it
            Cache.saveList(ctx, it)
        }
    }

    // ---- Bekijken ----

    fun openLink(text: String) {
        // Nog bezig met laden, of deze playlist staat al open: niets doen (snel achter elkaar tikken mag).
        if (_ui.value.loading) return
        val id = Spotify.parseLink(text)?.id
        if (id != null && _ui.value.preview?.list?.id == id) return
        if (id == null && !Spotify.isShortLink(text)) {
            _ui.update { it.copy(error = "Dat is geen Spotify-link. Deel een playlist, album of nummer.") }
            return
        }
        open { Spotify.resolve(text) ?: error("deze link wijst niet naar een playlist, album of nummer") }
    }

    fun openFolder(f: LocalFolder) {
        val link = f.snapshot?.link ?: return
        open { link }
    }

    private fun open(link: () -> SpLink) {
        _ui.update { it.copy(loading = true, error = null) }
        scope.launch {
            var shownOld: String? = null
            try {
                val l = link()
                // Eerder opgehaald: die lijst meteen tonen, terwijl de verse wordt opgehaald.
                val recent = spotifyCache[l.id]?.takeIf { System.currentTimeMillis() - it.first < 60_000 }
                if (recent == null) Cache.loadList(ctx, l.id)?.let { (_, old) ->
                    show(old, stale = true, onlyIfOpen = false)
                    shownOld = old.id
                }
                val p = try {
                    spotify(l, maxAgeMs = 60_000)
                } catch (e: NotPublic) {
                    markHidden(l.id)
                    throw e
                }
                log("${p.kind.label.lowercase()} '${p.name}': ${p.tracks.size} nummers")
                // Ook het startscherm bijwerken, ook als je intussen al terug bent.
                liveFromList(p)
                // Intussen teruggegaan of iets anders geopend: niet terugspringen.
                val diff = show(p, stale = false, onlyIfOpen = shownOld != null) ?: return@launch
                logChoice(p, diff)
                autoRemove(p, diff)
            } catch (e: Throwable) {
                log("ophalen mislukt: $e")
                val why = if (e is NotPublic) "niet openbaar" else "Spotify niet bereikbaar"
                _ui.update { s ->
                    val old = s.preview?.takeIf { it.stale && it.list.id == shownOld }
                    s.copy(
                        loading = false,
                        preview = old?.copy(failed = why) ?: s.preview,
                        error = when {
                            old != null && e is NotPublic -> "Spotify laat deze playlist niet meer zien (privé of verwijderd). Je ziet de lijst van de vorige keer."
                            old != null -> "Spotify is niet bereikbaar; je ziet de lijst van de vorige keer."
                            e is NotPublic -> e.message
                            else -> "Ophalen mislukt: ${e.message}"
                        },
                    )
                }
            }
        }
    }

    /** Zet de lijst op het scherm. Met [onlyIfOpen] alleen als deze lijst nog open staat. Geeft de vergelijking, of null. */
    private fun show(p: SpPlaylist, stale: Boolean, onlyIfOpen: Boolean): Diff? {
        var diff: Diff? = null
        _ui.update { s ->
            val cur = s.preview?.takeIf { it.list.id == p.id }
            if (onlyIfOpen && cur == null) {
                diff = null
                return@update s.copy(loading = false)
            }
            val d = Store.diff(p, s.folders, cur?.chosen)
            diff = d
            s.copy(
                loading = false,
                preview = Preview(p, d, d.missing.map { Row(it) }, cur?.chosen, cur?.auto, stale),
                undo = s.undo?.takeIf { u -> u.listId == p.id },
                error = null,
            )
        }
        return diff
    }

    /** Schrijft in de log waarom deze map gekozen is en hoe de andere mappen scoren. */
    private fun logChoice(p: SpPlaylist, d: Diff) {
        log("Spotify: ${p.tracks.size} nummers in '${p.name}'")
        log("doel: ${d.target.folderName} (${d.target.kind}) · ${d.present.size} aanwezig, ${d.missing.size} ontbreken" +
            if (d.duplicates > 0) ", ${d.duplicates} dubbel in de lijst" else "")
        d.dupes.forEach { du ->
            log("  dubbel: ${du.track.artist} – ${du.track.title} op plek ${du.entries.joinToString { "${it.first}" }}" +
                if (du.differentIds) " (verschillende Spotify-versies)" else "")
        }
        if (d.missing.isNotEmpty()) log("  ontbreken: " + d.missing.take(12).joinToString { "${it.artist} – ${it.title}" } + if (d.missing.size > 12) " …" else "")
        d.target.folder?.let { f ->
            d.present.forEach { t ->
                val file = Store.fileFor(f, t) ?: return@forEach
                if (file.name != Store.fileName(t)) log("  herkend: ${t.artist} – ${t.title}  ←  ${file.name}")
            }
        }
        d.options.filter { it.present > 0 }.take(4).forEach {
            log("  ${it.folder.name}: ${it.present} van ${p.tracks.size - d.duplicates}" + (it.ownedBy?.let { o -> " (hoort bij $o)" } ?: ""))
        }
    }

    /** Na een nieuwe scan of een andere mapkeuze opnieuw vergelijken, maar de voortgang per nummer bewaren. */
    private fun refreshed(old: Preview, folders: List<LocalFolder>, chosen: String? = old.chosen): Preview {
        val diff = Store.diff(old.list, folders, chosen)
        val byUri = old.rows.associateBy { it.track.uri }
        val stillMissing = diff.missing.map { t -> byUri[t.uri] ?: Row(t) }
        // Wat bezig is, net gelukt is of mislukte (ook een vervangen versie) blijft zichtbaar.
        val missingUris = stillMissing.map { it.track.uri }.toSet()
        val kept = old.rows.filter { it.track.uri !in missingUris && (it.step.busy || it.step == Step.DONE || it.step == Step.FAILED) }
        return Preview(old.list, diff, stillMissing + kept, chosen, stale = old.stale, failed = old.failed)
    }

    /** Kies zelf de map: een bestaande (naam), of [Store.NEW_FOLDER]. Er wordt nog niets geschreven. */
    fun chooseTarget(name: String) {
        val s = _ui.value
        val p = s.preview ?: return
        if (p.rows.any { it.step.busy }) return
        val next = refreshed(p, s.folders, name)
        logChoice(p.list, next.diff)
        _ui.update { it.copy(preview = next) }
    }

    /** Onthoud de map waar we nu in gaan schrijven, zodat een nieuwe scan dezelfde map blijft tonen. */
    private fun pin(p: Preview) = _ui.update { s ->
        s.copy(preview = s.preview?.takeIf { it.list.id == p.list.id }?.copy(chosen = p.diff.target.folderName))
    }

    fun closePreview() {
        stopListening()
        _ui.update { it.copy(preview = null, error = null) }
    }

    // ---- Uit Spotify gehaald: opruimen ----

    /** Weinig nummers uit Spotify gehaald: vanzelf naar de prullenbak, met "Terugzetten". Veel: eerst bevestigen. */
    private suspend fun autoRemove(p: SpPlaylist, d: Diff) {
        // Op de stand van de vorige keer nooit iets weghalen; dat gebeurt na het opnieuw inlezen.
        if (_ui.value.cached) return
        val items = Store.removable(p, d)
        if (items.isEmpty()) return
        if (!Store.safeToAutoRemove(items.size, d.target.folder?.snapshot?.tracks?.size ?: 0)) {
            log("${items.size} nummers uit Spotify gehaald in '${p.name}': niet vanzelf weggehaald, bevestig in de playlist")
            return
        }
        removeNow(p, d, items)
    }

    /** Je tikte op "Weghalen" bij veel tegelijk. */
    fun removeConfirmed() {
        val p = _ui.value.preview ?: return
        if (!settled()) return
        scope.launch { removeNow(p.list, p.diff, Store.removable(p.list, p.diff)) }
    }

    private suspend fun removeNow(p: SpPlaylist, d: Diff, items: List<Pair<LocalTrack, LocalFile>>): Int {
        val t = tree ?: return 0
        val f = d.target.folder ?: return 0
        val moved = items.mapNotNull { (track, file) ->
            t.moveToTrash(f.docId, file)?.let { id ->
                log("weggehaald (uit Spotify gehaald): ${track.artist} – ${track.title}  →  prullenbak")
                id to file.name
            } ?: run { log("weghalen lukte niet, blijft staan: ${file.name}"); null }
        }
        if (moved.isEmpty()) return 0
        // Het sync-bestand volgt nu de huidige lijst, zodat deze nummers niet nog eens als "weg" tellen.
        settingsLock.withLock { t.putSidecar(f.docId, Store.sidecarJson(p, f.snapshot)) }
        _ui.update { s -> s.copy(undo = if (s.preview?.list?.id == p.id) Undo(p.id, f.docId, moved) else s.undo) }
        rescan(checkSpotify = false)
        return moved.size
    }

    /** Zet de net weggehaalde nummers terug. Ze tellen daarna niet meer als "uit Spotify gehaald". */
    fun undoRemove() {
        val u = _ui.value.undo ?: return
        val t = tree ?: return
        _ui.update { it.copy(undo = null) }
        scope.launch {
            u.items.forEach { (id, name) ->
                if (t.restore(id, u.folderId, name)) log("teruggezet: $name") else log("terugzetten lukte niet: $name (staat nog in de prullenbak)")
            }
            rescan(checkSpotify = false)
        }
    }

    fun dismissUndo() = _ui.update { it.copy(undo = null) }

    /**
     * Naar beneden getrokken in een playlist: Spotify opnieuw ophalen, de mappen opnieuw lezen en de
     * actuele stand tonen. Loopt er nog een download, dan blijft de voortgang per nummer staan.
     */
    fun refreshPreview() {
        val p = _ui.value.preview ?: return
        if (_ui.value.refreshing) return
        _ui.update { it.copy(refreshing = true, error = null) }
        scope.launch {
            try {
                val list = spotify(SpLink(p.list.kind, p.list.id), maxAgeMs = 0)
                val t = tree
                val folders = if (t == null) _ui.value.folders else {
                    settingsLock.withLock { flushPending(t) }
                    t.scan().first.also { fs -> fs.forEach { it.present } }
                }
                _ui.update { s ->
                    val cur = s.preview?.takeIf { it.list.id == p.list.id }
                    val fresh = when {
                        cur == null -> null
                        cur.rows.any { it.step.busy } -> refreshed(cur.copy(list = list, stale = false), folders)
                        else -> Store.diff(list, folders, cur.chosen).let { d -> Preview(list, d, d.missing.map { Row(it) }, cur.chosen) }
                    }
                    s.copy(refreshing = false, folders = folders, preview = fresh ?: s.preview)
                }
                log("ververst: ${list.name}, ${list.tracks.size} nummers")
                liveFromList(list)
                _ui.value.preview?.takeIf { it.list.id == list.id }?.let { logChoice(list, it.diff); autoRemove(list, it.diff) }
            } catch (e: Throwable) {
                log("verversen mislukt: $e")
                if (e is NotPublic) markHidden(p.list.id)
                _ui.update {
                    it.copy(
                        refreshing = false,
                        preview = it.preview?.takeIf { pv -> pv.list.id == p.list.id && pv.stale }
                            ?.copy(failed = if (e is NotPublic) "niet openbaar" else "Spotify niet bereikbaar") ?: it.preview,
                        error = if (e is NotPublic) e.message else "Verversen mislukt: ${e.message}",
                    )
                }
            }
        }
    }

    fun dismissError() = _ui.update { it.copy(error = null) }

    fun showError(text: String) = _ui.update { it.copy(error = text) }

    /**
     * Koppelt de map aan deze Spotify-lijst zonder iets te downloaden, door ons eigen sync-bestand
     * erin te zetten. Voor als alles er al staat maar de map nog niet herkend werd.
     */
    fun linkFolder() {
        val p = _ui.value.preview ?: return
        if (!settled()) return
        val t = tree ?: return
        if (p.list.kind == Kind.TRACK) return
        scope.launch {
            try {
                val folderId = t.folder(p.diff.target.folderName)
                t.putSidecar(folderId, Store.sidecarJson(p.list, p.diff.target.folder?.snapshot))
                pin(p)
                log("gekoppeld: ${p.diff.target.folderName} ↔ ${p.list.name}")
                rescan()
            } catch (e: Throwable) {
                log("koppelen mislukt: $e")
                _ui.update { it.copy(error = "Koppelen mislukt: ${e.message}") }
            }
        }
    }

    // ---- Downloaden ----

    fun downloadMissing() {
        val p = _ui.value.preview ?: return
        if (!settled()) return
        enqueue(p, p.rows.filter { it.step == Step.IDLE || it.step == Step.FAILED || it.step == Step.NOT_FOUND })
    }

    fun downloadOne(uri: String) {
        val p = _ui.value.preview ?: return
        val row = p.rows.firstOrNull { it.track.uri == uri } ?: return
        if (row.step.busy || row.step == Step.DONE) return
        if (!settled()) return
        enqueue(p, listOf(row))
    }

    // ---- Songteksten ----

    /**
     * Wat we per bestand al weten over de songtekst: "S" = heeft er een met tijden (klaar),
     * "P:<tijd>" = alleen gewone tekst, "N:<tijd>" = geen; met de tijd van de laatste keer zoeken.
     * Zo leest de app een bestand maar één keer en vraagt LRCLIB pas na [LYRICS_RETRY_DAYS] opnieuw.
     */
    private val lyricsMemo = ctx.getSharedPreferences("lyrics", Context.MODE_PRIVATE)
    private val lyricsLock = Mutex()

    data class LyricsCount(val total: Int, val has: Int, val added: Int)

    private val lyricsBusy = java.util.Collections.synchronizedSet(HashSet<String>())
    private val homeLyricsLock = Mutex()

    private fun setLyrics(id: String, f: (LyricsRun) -> LyricsRun) =
        _ui.update { s -> s.copy(lyrics = s.lyrics + (id to f(s.lyrics[id] ?: LyricsRun(id)))) }

    /**
     * Vult de songteksten aan van de nummers in [folder] die bij [list] horen.
     *
     * Eerst alleen op de telefoon kijken welke nummers er een hebben (wat al bekeken is, staat
     * onthouden; dat gaat dus meteen). Daarna pas LRCLIB, en alleen voor nummers zónder songtekst
     * die de laatste [LYRICS_RETRY_DAYS] dagen niet al opgezocht zijn. Met [upgrade] (alleen 's nachts)
     * krijgen nummers met gewone tekst ook nog de getimede versie als LRCLIB die heeft.
     * Een bestaande songtekst wordt nooit vervangen of weggehaald.
     */
    private suspend fun fillLyrics(t: Tree, list: SpPlaylist, folder: LocalFolder, deadline: Long, upgrade: Boolean = false): LyricsCount {
        val items = list.tracks.distinctBy { it.uri }.mapNotNull { tr -> Store.fileFor(folder, tr)?.docId?.let { tr to it } }.distinctBy { it.second }
        return fillLyricsFor(t, list.id, folder.name, items, if (list.kind == Kind.ALBUM) list.name else null, deadline, upgrade)
    }

    private suspend fun fillLyricsFor(
        t: Tree, id: String, label: String, items: List<Pair<SpTrack, String>>, album: String?, deadline: Long, upgrade: Boolean,
    ): LyricsCount {
        if (!lyricsBusy.add(id)) return LyricsCount(0, 0, 0)
        try {
            val now = System.currentTimeMillis()
            val retry = LYRICS_RETRY_DAYS * 86_400_000L
            setLyrics(id) { LyricsRun(id, total = items.size, added = it.added) }

            val state = HashMap<String, Id3.LyricsState>()
            val searchedAt = HashMap<String, Long>()
            items.forEachIndexed { i, (_, docId) ->
                if (i % 10 == 0) setLyrics(id) { it.copy(checked = i) }
                val memo = lyricsMemo.getString(docId, null)
                val st = when {
                    memo == "S" -> Id3.LyricsState.SYNCED
                    memo != null -> if (memo.startsWith("P")) Id3.LyricsState.PLAIN else Id3.LyricsState.NONE
                    else -> {
                        val read = runCatching { t.readTag(docId) }.getOrNull()?.let { Id3.lyricsState(it) } ?: Id3.LyricsState.NONE
                        lyricsMemo.edit().putString(docId, when (read) { Id3.LyricsState.SYNCED -> "S"; Id3.LyricsState.PLAIN -> "P:0"; else -> "N:0" }).apply()
                        read
                    }
                }
                state[docId] = st
                searchedAt[docId] = memo?.substringAfter(':', "")?.toLongOrNull() ?: 0L
            }
            fun missing() = items.filter { state[it.second] == Id3.LyricsState.NONE }.map { it.first.uri }
            val toSearch = items.filter { (_, d) ->
                state[d] != Id3.LyricsState.SYNCED && now - (searchedAt[d] ?: 0L) >= retry &&
                    (state[d] == Id3.LyricsState.NONE || upgrade)
            }.sortedBy { state[it.second] != Id3.LyricsState.NONE }
            val noneToSearch = toSearch.count { state[it.second] == Id3.LyricsState.NONE }
            setLyrics(id) {
                it.copy(checked = items.size, known = true, has = items.size - missing().size, missing = missing(), searching = noneToSearch)
            }

            var added = 0
            var left = noneToSearch
            if (toSearch.isNotEmpty()) lyricsLock.withLock {
                for ((tr, docId) in toSearch) {
                    if (System.currentTimeMillis() > deadline) break
                    val was = state[docId]
                    try {
                        val found = Lrclib.find(tr.title, tr.artist, album, tr.durationMs)
                        delay(250)
                        var st = was ?: Id3.LyricsState.NONE
                        if (found != null && (st == Id3.LyricsState.NONE || found.synced.isNotEmpty())) {
                            val bytes = t.readBytes(docId)
                            if (bytes != null) {
                                val fresh = Id3.lyricsState(bytes)
                                if (fresh == Id3.LyricsState.SYNCED) st = fresh
                                else Id3.addLyrics(bytes, found, onlySynced = fresh == Id3.LyricsState.PLAIN)?.let { out ->
                                    t.overwrite(docId, out, bytes)
                                    added++
                                    st = if (found.synced.isNotEmpty()) Id3.LyricsState.SYNCED else Id3.LyricsState.PLAIN
                                    log("songtekst toegevoegd: $label/${tr.title}" + if (found.synced.isNotEmpty()) " (getimed)" else "")
                                }
                            }
                        }
                        state[docId] = st
                        lyricsMemo.edit().putString(docId, when (st) { Id3.LyricsState.SYNCED -> "S"; Id3.LyricsState.PLAIN -> "P:$now"; else -> "N:$now" }).apply()
                    } catch (e: Throwable) {
                        log("songtekst '${tr.title}': ${e.message}")
                    }
                    if (was == Id3.LyricsState.NONE) left--
                    val m = missing()
                    setLyrics(id) { it.copy(has = items.size - m.size, missing = m, searching = left.coerceAtLeast(0), added = added) }
                }
            }
            val m = missing()
            setLyrics(id) { it.copy(has = items.size - m.size, missing = m, searching = 0, added = added, over = true) }
            if (added > 0) log("songteksten '$label': $added toegevoegd, ${items.size - m.size} van ${items.size} hebben er nu een")
            return LyricsCount(items.size, items.size - m.size, added)
        } finally {
            lyricsBusy.remove(id)
        }
    }

    /**
     * Zet de ReplayGain-waarde in nummers die er nog geen hebben (van voor deze versie, of van spotDL),
     * zodat Vibes MP3 elk nummer meteen op het goede volume begint. Eén keer per bestand.
     */
    private val gainMemo = ctx.getSharedPreferences("gain", Context.MODE_PRIVATE)

    private suspend fun fillGain(t: Tree, list: SpPlaylist, folder: LocalFolder, deadline: Long): Int =
        fillGainFor(t, folder.name, list.tracks.mapNotNull { Store.fileFor(folder, it)?.docId }, deadline)

    private suspend fun fillGainFor(t: Tree, label: String, docIds: List<String>, deadline: Long): Int {
        val items = docIds.distinct().filter { !gainMemo.contains(it) }
        if (items.isEmpty()) return 0
        var added = 0
        val tmp = File(ctx.cacheDir, "gain.mp3")
        for (docId in items) {
            if (System.currentTimeMillis() > deadline) break
            lyricsLock.withLock {
                try {
                    val tag = t.readTag(docId)
                    if (tag != null && Id3.hasGain(tag)) { gainMemo.edit().putString(docId, "G").apply(); return@withLock }
                    val bytes = t.readBytes(docId) ?: return@withLock
                    tmp.writeBytes(bytes)
                    val gain = Gain.measure(tmp)?.let(Gain::tagValue)
                    val out = gain?.let { Id3.addGain(bytes, it) }
                    if (out != null) { t.overwrite(docId, out, bytes); added++ }
                    gainMemo.edit().putString(docId, if (out != null) "G" else "F").apply()
                } catch (e: Throwable) {
                    log("volume meten: ${e.message}")
                } finally {
                    tmp.delete()
                }
            }
        }
        if (added > 0) log("volume '$label': $added nummers gemeten")
        return added
    }

    /**
     * Alle andere mp3's in de hoofdmap (niet uit een Spotify-playlist, of in een map zonder koppeling):
     * ook een songtekst en volume, gezocht op titel en artiest uit het bestand. Gaat na de playlists,
     * dus wat daar al gedaan is wordt overgeslagen.
     */
    private suspend fun fillLoose(t: Tree, folders: List<LocalFolder>, deadline: Long) {
        val files = folders.flatMap { it.files } + runCatching { t.rootFiles() }.getOrDefault(emptyList())
        val items = files.mapNotNull { f ->
            val docId = f.docId ?: return@mapNotNull null
            val base = f.name.substringBeforeLast('.')
            val title = f.title?.takeIf { it.isNotBlank() && it != base } ?: base.substringAfter(" - ")
            val artist = f.artist?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: base.substringBefore(" - ", "")
            if (artist.isBlank() || f.durationMs <= 0) null else SpTrack(title, artist, f.durationMs, "doc:$docId") to docId
        }
        runCatching { fillLyricsFor(t, LOOSE, "losse nummers", items, null, deadline, upgrade = false) }
        runCatching { fillGainFor(t, "losse nummers", files.mapNotNull { it.docId }, deadline) }
    }

    private fun homeLoose(folders: List<LocalFolder>) {
        val t = tree ?: return
        scope.launch { homeLyricsLock.withLock { fillLoose(t, folders, deadline = Long.MAX_VALUE) } }
    }

    fun autoLyrics() {
        val p = _ui.value.preview ?: return
        if (p.stale || p.failed != null) return
        val t = tree ?: return
        val folder = p.diff.target.folder ?: return
        scope.launch {
            runCatching { fillLyrics(t, p.list, folder, deadline = Long.MAX_VALUE) }
            runCatching { fillGain(t, p.list, folder, deadline = Long.MAX_VALUE) }
        }
    }

    private fun homeLyrics(f: LocalFolder, p: SpPlaylist) {
        val t = tree ?: return
        if (p.kind == Kind.TRACK || f.present == 0) return
        scope.launch {
            homeLyricsLock.withLock {
                runCatching { fillLyrics(t, p, f, deadline = Long.MAX_VALUE) }
                runCatching { fillGain(t, p, f, deadline = Long.MAX_VALUE) }
            }
        }
    }

    // ---- Andere versie ----

    fun openSwap(track: SpTrack) {
        val p = _ui.value.preview ?: return
        // Speelt dit nummer al, dan speelt het door (en staat het in "Andere versie" als spelend);
        // iets anders stopt.
        if (_ui.value.listen?.key != "track:${track.uri}") stopListening()
        val folder = p.diff.target.folder
        val file = folder?.let { Match.find(Match.wanted(track), it.files) }
        // De versie die nu gebruikt is of wordt: net gedownload, zelf gekozen, of (nog niet gedownload) de keuze van de app.
        val current = p.rows.firstOrNull { it.track.uri == track.uri }?.pick
            ?: folder?.snapshot?.picks?.get(Store.trackId(track.uri))
            ?: suggested[track.uri]?.takeIf { file == null }
        val q = Matcher.query(track)
        _ui.update { it.copy(swap = Swap(track, file, current?.videoId, current, q)) }
        searchSwap(q)
    }

    fun searchSwap(query: String) {
        _ui.update { s -> s.copy(swap = s.swap?.copy(query = query, loading = true, error = null)) }
        scope.launch {
            try {
                val found = YtMusic.search(query)
                val sw = _ui.value.swap?.takeIf { it.query == query } ?: return@launch
                val default = query == Matcher.query(sw.track)
                // Nog niet gedownload en niets gekozen: de versie die de app zou nemen, zoals bij downloaden.
                var cur = sw.currentHit
                if (cur == null && sw.inFolder == null && default) {
                    cur = Matcher.best(sw.track, found)?.first?.also { remember(sw.track, it) }
                }
                // De gebruikte versie bovenaan; staat hij niet tussen de resultaten, dan erbij (alleen bij de standaardzoekvraag).
                val top = cur?.let { c -> found.firstOrNull { it.videoId == c.videoId } ?: c.takeIf { default } }
                val hits = listOfNotNull(top) + found.filter { it.videoId != top?.videoId }
                _ui.update { s ->
                    s.copy(swap = s.swap?.takeIf { it.query == query }?.copy(hits = hits, loading = false, current = cur?.videoId, currentHit = cur) ?: s.swap)
                }
                if (_ui.value.swap?.query == query) prefetch(hits)
            } catch (e: Throwable) {
                _ui.update { s -> s.copy(swap = s.swap?.copy(loading = false, error = "Zoeken mislukt: ${e.message}")) }
            }
        }
    }

    fun closeSwap() {
        prefetchJob?.cancel()
        // Het nummer zelf (al spelend vanuit de lijst) mag doorspelen; een andere versie stopt.
        val sw = _ui.value.swap
        if (sw == null || _ui.value.listen?.key != "track:${sw.track.uri}") stopListening()
        _ui.update { it.copy(swap = null) }
    }

    // ---- Instellingen ----

    fun setWifiOnly(on: Boolean) {
        prefs.edit().putBoolean("wifiOnly", on).apply()
        _ui.update { it.copy(wifiOnly = on) }
    }

    fun setNightly(on: Boolean) {
        _ui.update { it.copy(nightly = on) }
        prefs.edit().putBoolean("nightly", on).apply()
        // Vanaf nu tellen: de eerste ronde is de eerstvolgende 3:00.
        if (on) AutoSync.markBase(ctx)
        scope.launch {
            settingsLock.withLock { AutoSync.schedule(ctx, on) }
            log(if (on) "elke nacht bijwerken: aan (${AutoSync.plannedState(ctx)}; ${AutoSync.backgroundState(ctx)})" else "elke nacht bijwerken: uit")
        }
    }

    /** Zit de telefoon nu op mobiele data (of een andere verbinding waarvoor je betaalt)? */
    fun onMeteredNetwork(): Boolean {
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        return cm.activeNetwork != null && cm.isActiveNetworkMetered
    }

    /**
     * Zet deze playlist aan of uit voor het nachtelijk bijwerken. Dat staat in het sync-bestand van de
     * map, dus de map wordt daarbij ook gekoppeld. Aanzetten zet het nachtelijk bijwerken zelf ook aan.
     */
    fun setAuto(on: Boolean) {
        val p = _ui.value.preview ?: return
        val t = tree ?: return
        if (p.list.kind == Kind.TRACK) return
        if (!settled()) return
        // Meteen omzetten op het scherm; het opslaan volgt op de achtergrond.
        _ui.update { s -> s.copy(preview = s.preview?.takeIf { it.list.id == p.list.id }?.copy(auto = on) ?: s.preview) }
        if (on && !_ui.value.nightly) setNightly(true)
        // Direct op de telefoon bewaren (ook als je de app meteen sluit). Het sync-bestand in de map
        // volgt meteen hierna, of anders bij de volgende start of de nachtelijke ronde.
        val name = p.diff.target.folderName
        val prev = _ui.value.folders.firstOrNull { it.name == name }?.snapshot ?: p.diff.target.folder?.snapshot
        prefs.edit().putString(PENDING + name, Store.sidecarJson(p.list, prev, auto = on)).apply()
        pin(p)
        log("${p.list.name}: elke nacht ${if (on) "aan" else "uit"}")
        scope.launch {
            settingsLock.withLock {
                try {
                    val written = flushPending(t)
                    // Alleen deze map bijwerken in plaats van alles opnieuw in te lezen.
                    if (written.keys.any { n -> _ui.value.folders.none { it.name == n } }) {
                        rescan(checkSpotify = false)
                    } else if (written.isNotEmpty()) {
                        _ui.update { s ->
                            val folders = s.folders.map { f -> written[f.name]?.let { f.copy(snapshot = it) } ?: f }
                            s.copy(folders = folders, preview = s.preview?.let { pv -> refreshed(pv, folders).copy(auto = pv.auto) })
                        }
                    }
                } catch (e: Throwable) {
                    log("instellen mislukt: $e")
                    _ui.update { s ->
                        s.copy(
                            error = "Instellen mislukt: ${e.message}",
                            preview = s.preview?.takeIf { it.list.id == p.list.id }?.copy(auto = null) ?: s.preview,
                        )
                    }
                }
            }
        }
    }

    /**
     * Schrijft keuzes die al op de telefoon bewaard zijn maar nog niet in de map staan. Staat er al een
     * sync-bestand van dezelfde playlist, dan passen we alleen "auto" aan, zodat gekozen versies blijven.
     */
    private fun flushPending(t: Tree): Map<String, Snapshot> {
        val out = HashMap<String, Snapshot>()
        prefs.all.keys.filter { it.startsWith(PENDING) }.forEach { key ->
            val name = key.removePrefix(PENDING)
            val pending = prefs.getString(key, null) ?: return@forEach
            try {
                val folderId = t.folder(name)
                val want = org.json.JSONObject(pending)
                val current = t.readSidecar(folderId)?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
                val json = if (current != null && current.optString("source") == want.optString("source")) {
                    current.put("auto", want.optBoolean("auto")).toString(1)
                } else {
                    pending
                }
                t.putSidecar(folderId, json)
                // Alleen weghalen als er intussen niet opnieuw getikt is.
                if (prefs.getString(key, null) == pending) prefs.edit().remove(key).apply()
                Store.parseSidecar(json)?.let { out[name] = it }
            } catch (e: Throwable) {
                log("instelling voor $name nog niet opgeslagen in de map: ${e.message}")
            }
        }
        return out
    }

    // ---- 's Nachts bijwerken ----

    data class AutoResult(
        val downloaded: Int, val notFound: Int, val failed: Int, val remaining: Int, val lists: Set<String>,
        val started: Long = System.currentTimeMillis(),
        /** De lijsten waar iets nieuws in kwam, om vanuit de melding te openen. */
        val links: Set<SpLink> = emptySet(),
    )

    /**
     * Haalt voor elke gekoppelde playlist de nieuwe nummers binnen, tot [deadline]. Vervangt en
     * verwijdert nooit iets. Een lijst die ineens leeg of veel korter is, wordt overgeslagen.
     */
    suspend fun autoSync(deadline: Long): AutoResult {
        nightActive = true
        try {
            val t = tree ?: return AutoResult(0, 0, 0, 0, emptySet()).also {
                log("nacht: geen hoofdmap gekozen")
                saveNightly("geen hoofdmap gekozen")
            }
            if (pending.get() > 0) {
                log("nacht: er loopt al een download, deze ronde overgeslagen")
                return AutoResult(0, 0, 0, 0, emptySet())
            }
            return autoSyncRun(t, System.currentTimeMillis(), deadline)
        } finally {
            nightActive = false
        }
    }

    private suspend fun autoSyncRun(t: Tree, started: Long, deadline: Long): AutoResult {
        log("nacht: bijwerken gestart")
        settingsLock.withLock { flushPending(t) }
        val (folders, _) = t.scan()
        var downloaded = 0
        var notFound = 0
        var failed = 0
        var remaining = 0
        var removedCount = 0
        var hidden = 0
        var lyricsAdded = 0
        val lists = LinkedHashSet<String>()
        val links = LinkedHashSet<SpLink>()
        val marked = folders.filter { it.linked && it.snapshot?.auto == true && it.snapshot.link?.kind != Kind.TRACK }
        if (marked.isEmpty()) log("nacht: geen playlists aangezet voor elke nacht")
        for (f in marked) {
            val snap = f.snapshot ?: continue
            val p = try {
                Spotify.fetch(snap.link!!)
            } catch (e: NotPublic) {
                log("nacht: ${f.name} overgeslagen, Spotify laat deze playlist niet meer zien (privé of verwijderd)")
                hidden++
                continue
            } catch (e: Throwable) {
                log("nacht: ${f.name} ophalen mislukt: ${e.message}")
                continue
            }
            if (p.tracks.isEmpty() || (snap.tracks.size >= 10 && p.tracks.size < snap.tracks.size / 2)) {
                log("nacht: ${f.name} overgeslagen, de lijst lijkt niet te kloppen (${p.tracks.size} nummers, was ${snap.tracks.size})")
                continue
            }
            val d = Store.diff(p, folders, chosen = f.name)
            if (d.target.folder?.name != f.name) continue
            val gone = Store.removable(p, d)
            if (gone.isNotEmpty()) {
                if (Store.safeToAutoRemove(gone.size, snap.tracks.size)) removedCount += removeNow(p, d, gone)
                else log("nacht: ${f.name}: ${gone.size} uit Spotify gehaald, te veel om vanzelf weg te halen")
            }
            // Songteksten aanvullen van wat er al stond (nieuwe downloads krijgen er vanzelf een).
            if (System.currentTimeMillis() < deadline) {
                runCatching { fillLyrics(t, p, f, deadline, upgrade = true) }.getOrNull()?.takeIf { it.added > 0 }?.let { lyricsAdded += it.added }
                runCatching { fillGain(t, p, f, deadline) }
            }
            if (d.missing.isEmpty()) continue
            log("nacht: ${f.name}: ${d.missing.size} nieuw")
            t.cleanParts(f.docId)
            t.putSidecar(f.docId, Store.sidecarJson(p, snap))
            for (track in d.missing) {
                if (System.currentTimeMillis() > deadline) {
                    remaining++
                    continue
                }
                val step = downloadLock.withLock { runOne(Task(p, track, f.docId, f.name, snap.picks)) }
                when (step) {
                    Step.DONE -> { downloaded++; lists += p.name; links += SpLink(p.kind, p.id) }
                    Step.NOT_FOUND -> notFound++
                    Step.FAILED -> failed++
                    else -> {}
                }
            }
        }
        if (System.currentTimeMillis() < deadline) fillLoose(t, folders, deadline)
        val parts = buildList {
            add(if (downloaded == 0) "niets nieuws" else "$downloaded ${if (downloaded == 1) "nieuw nummer" else "nieuwe nummers"}")
            if (notFound > 0) add("$notFound niet gevonden")
            if (failed > 0) add("$failed mislukt")
            if (remaining > 0) add("$remaining volgen nog")
            if (removedCount > 0) add("$removedCount weggehaald")
            if (hidden > 0) add("$hidden niet openbaar")
            if (lyricsAdded > 0) add("$lyricsAdded ${if (lyricsAdded == 1) "songtekst" else "songteksten"} aangevuld")
        }
        val stamp = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.forLanguageTag("nl")).format(java.util.Date())
        saveNightly("$stamp · ${parts.joinToString(" · ")}")
        log("nacht: klaar, ${parts.joinToString(", ")}")
        rescan(checkSpotify = false)
        return AutoResult(downloaded, notFound, failed, remaining, lists, started, links)
    }

    private fun saveNightly(text: String) {
        prefs.edit().putString("lastNightly", text).apply()
        _ui.update { it.copy(lastNightly = text) }
    }

    /** Downloadt deze versie, vervangt het huidige bestand (als dat er is) en onthoudt de keuze. */
    fun pickVersion(hit: YtHit) {
        val s = _ui.value
        val sw = s.swap ?: return
        // Dezelfde versie als nu: niets opnieuw downloaden.
        if (hit.videoId == sw.current) return
        var p = s.preview ?: return
        val existing = p.rows.firstOrNull { it.track.uri == sw.track.uri }
        if (existing?.step?.busy == true) return
        if (!settled()) return
        if (existing == null) {
            p = p.copy(rows = p.rows + Row(sw.track))
            _ui.update { it.copy(preview = p) }
        }
        stopListening()
        _ui.update { it.copy(swap = null) }
        log("andere versie voor '${sw.track.title}': ${hit.title} — ${hit.artist} (${hit.videoId})" +
            (sw.inFolder?.let { " vervangt ${it.name}" } ?: ""))
        enqueue(p, listOf(p.rows.first { it.track.uri == sw.track.uri }), forced = hit, replace = sw.inFolder)
    }

    private fun enqueue(p: Preview, rows: List<Row>, forced: YtHit? = null, replace: LocalFile? = null) {
        val t = tree ?: run {
            _ui.update { it.copy(error = "Kies eerst je hoofdmap.") }
            return
        }
        if (rows.isEmpty()) return
        rows.forEach { r -> setRow(p.list.id, r.track.uri) { it.copy(step = Step.WAITING, note = "", progress = 0f) } }
        // Een nieuwe reeks, of erbij in de reeks die al loopt.
        _ui.update { s ->
            val b = s.batch?.takeIf { !it.over }
            val link = SpLink(p.list.kind, p.list.id)
            s.copy(batch = if (b == null) Batch(p.list.name, rows.size, links = setOf(link))
            else b.copy(total = b.total + rows.size, name = if (b.name == p.list.name) b.name else "Vibes Sync", links = b.links + link))
        }
        DownloadService.start(ctx)
        scope.launch {
            try {
                val folderId = t.folder(p.diff.target.folderName)
                pin(p)
                t.cleanParts(folderId).takeIf { it > 0 }?.let { log("$it afgebroken download(s) opgeruimd in ${p.diff.target.folderName}") }
                // Ons eigen sync-bestand: zo herkent de app de map de volgende keer, ook met een andere naam.
                val snapshot = p.diff.target.folder?.snapshot
                val newPick = forced?.let { mapOf(Store.trackId(rows.first().track.uri) to it) } ?: emptyMap()
                if (p.list.kind != Kind.TRACK) t.putSidecar(folderId, Store.sidecarJson(p.list, snapshot, newPick))
                val picks = snapshot?.picks.orEmpty() + newPick
                // Eerst allemaal tellen, dan pas versturen: anders kan een snel eerste nummer de reeks te vroeg afsluiten.
                pending.addAndGet(rows.size)
                rows.forEach { r -> jobs.send(Task(p.list, r.track, folderId, p.diff.target.folderName, picks, forced, replace)) }
            } catch (e: Throwable) {
                log("map klaarzetten mislukt: $e")
                // Deze nummers komen niet in de wachtrij; haal ze uit de telling zodat de melding klopt.
                _ui.update { s ->
                    s.copy(batch = s.batch?.let { b ->
                        val left = (b.total - rows.size).coerceAtLeast(0)
                        if (left == b.finished && pending.get() == 0) b.copy(total = left, over = true) else b.copy(total = left)
                    })
                }
                rows.forEach { r -> setRow(p.list.id, r.track.uri) { it.copy(step = Step.FAILED, note = "map niet beschikbaar: ${e.message}") } }
            }
        }
    }

    /** Stopt de reeks: het huidige nummer wordt afgebroken, de rest overgeslagen. Er wordt niets weggegooid. */
    fun stopAll() {
        if (pending.get() == 0) return
        stopping = true
        currentProcess?.let { runCatching { YoutubeDL.getInstance().destroyProcessById(it) } }
        log("gestopt door gebruiker")
    }

    private fun setRow(listId: String, uri: String, f: (Row) -> Row) = _ui.update { s ->
        val p = s.preview
        if (p == null || p.list.id != listId) s
        else s.copy(preview = p.copy(rows = p.rows.map { if (it.track.uri == uri) f(it) else it }))
    }

    private suspend fun runOne(task: Task): Step {
        val t = task.track
        val id = task.list.id
        val set = { f: (Row) -> Row -> setRow(id, t.uri, f) }
        val tr = tree ?: return Step.FAILED
        val fileName = Store.fileName(t)
        var videoId: String? = null
        try {
            // Laatste controle vlak voor het downloaden, met dezelfde vergelijking als de voorvertoning.
            if (task.replace == null && Match.find(Match.wanted(t), tr.files(task.folderId)) != null) {
                set { it.copy(step = Step.EXISTS, note = "stond er al, niet aangeraakt") }
                return Step.EXISTS
            }
            // Zelf gekozen versie (nu of eerder) gaat voor; anders zoeken we de beste zelf.
            val chosen = task.forced ?: task.picks[Store.trackId(t.uri)]
            // Al eerder bepaald (bij ▶ of in "Andere versie"): precies die versie, niet opnieuw zoeken.
            val earlier = suggested[t.uri]
            val (hit, score) = if (chosen != null) {
                log("eigen keuze voor '${t.title}': ${chosen.title} (${chosen.videoId})")
                chosen to 1.0
            } else if (earlier != null) {
                log("zelfde versie als voorbeluisterd voor '${t.title}': ${earlier.title} (${earlier.videoId})")
                earlier to Matcher.score(t, earlier)
            } else {
                set { it.copy(step = Step.SEARCHING) }
                val q = Matcher.query(t)
                val hits = YtMusic.search(q)
                log("zoek '$q': ${hits.size} resultaten")
                hits.take(5).forEach { h ->
                    log("  %.2f  %s — %s (%s)".format(Matcher.score(t, h), h.title, h.artist, time(h.durationMs)))
                }
                (Matcher.best(t, hits) ?: run {
                    set { it.copy(step = Step.NOT_FOUND, note = "geen goede treffer op YouTube Music; tik om zelf te zoeken") }
                    return Step.NOT_FOUND
                }).also { suggested[t.uri] = it.first }
            }
            videoId = hit.videoId
            set { it.copy(step = Step.DOWNLOADING, pick = hit, score = score) }

            if (!ready.await()) error("yt-dlp werkt niet")
            work.mkdirs()
            work.listFiles()?.filter { it.name.startsWith(hit.videoId) }?.forEach { it.delete() }
            val began = System.currentTimeMillis()
            // Eerst yt-dlp's "visionos"-variant: die hoeft YouTube's JavaScript niet door te rekenen, wat op
            // de telefoon zo'n 10 s per nummer scheelt. Zelfde bestand als de gewone manier. Lukt het niet,
            // dan nog één keer op de gewone manier.
            fun fetchMp3(quick: Boolean): File {
                work.listFiles()?.filter { it.name.startsWith(hit.videoId) }?.forEach { it.delete() }
                val req = YoutubeDLRequest("https://music.youtube.com/watch?v=${hit.videoId}")
                req.addOption("-f", "bestaudio/best")
                req.addOption("-x")
                req.addOption("--audio-format", "mp3")
                req.addOption("--audio-quality", "128K")
                req.addOption("--no-playlist")
                req.addOption("--no-mtime")
                req.addOption("--newline")
                if (quick) req.addOption("--extractor-args", "youtube:player_client=visionos")
                jsComponents(req)
                req.addOption("-o", File(work, "%(id)s.%(ext)s").absolutePath)
                val proc = "dl-${hit.videoId}-${System.nanoTime()}"
                currentProcess = proc
                if (stopping) error("gestopt")
                val res = YoutubeDL.getInstance().execute(req, proc) { p, _, line ->
                    if (p >= 0) {
                        set { it.copy(progress = p / 100f) }
                        _ui.update { it.copy(batch = it.batch?.copy(progress = p / 100f)) }
                    }
                    if (!line.contains("[download]") || line.contains("100%")) log(line)
                }
                res.err.lines().filter { it.isNotBlank() }.takeLast(8).forEach { log("! $it") }
                return File(work, "${hit.videoId}.mp3").takeIf { it.exists() } ?: error("yt-dlp maakte geen mp3")
            }
            val mp3 = try {
                fetchMp3(quick = true)
            } catch (e: Throwable) {
                if (stopping) throw e
                log("snelle manier lukte niet voor '${t.title}' (${e.message?.lines()?.lastOrNull { it.isNotBlank() }}), nu de gewone")
                set { it.copy(progress = 0f) }
                fetchMp3(quick = false)
            }

            set { it.copy(step = Step.SAVING) }
            // Bij een album of los nummer hebben we de echte hoes en albumnaam van Spotify.
            val list = task.list
            val coverUrl = if (list.kind != Kind.PLAYLIST && list.cover != null) list.cover else hit.thumb
            val cover = coverUrl?.let { runCatching { Http.bytes(it) }.getOrNull() }
            val album = if (list.kind == Kind.ALBUM) list.name else hit.album
            // Songtekst erbij als LRCLIB hem heeft; lukt dat niet, dan gewoon zonder.
            val lyrics = runCatching { Lrclib.find(t.title, t.artist, album, t.durationMs) }
                .onFailure { log("songtekst ophalen mislukt voor '${t.title}': ${it.message}") }.getOrNull()
            if (lyrics != null) log("songtekst gevonden voor '${t.title}'" + if (lyrics.synced.isNotEmpty()) " (getimed)" else "")
            // Andere versie van een nummer dat er al stond: had dat een songtekst en vindt LRCLIB nu
            // geen getimede, dan gaat de oude songtekst mee. Zo raak je hem nooit kwijt.
            val keep = if (task.replace?.docId != null && lyrics?.synced.isNullOrEmpty()) {
                tr.readTag(task.replace.docId!!)?.let { Id3.lyricFramesOf(it) }.orEmpty()
            } else emptyList()
            if (keep.isNotEmpty()) log("songtekst van de vorige versie meegenomen voor '${t.title}'")
            val gain = runCatching { Gain.measure(mp3) }.getOrNull()?.let(Gain::tagValue)
            Id3.write(mp3, t.title, t.artist, album, cover, lyrics, keep, gain)
            val written = tr.putFile(task.folderId, fileName, mp3, task.replace)
            mp3.delete()
            return if (written) {
                log("klaar: ${task.folderName}/$fileName (${(System.currentTimeMillis() - began) / 1000}s)")
                set { it.copy(step = Step.DONE, progress = 1f) }
                addFresh(task.list.id, t.uri)
                Step.DONE
            } else {
                set { it.copy(step = Step.EXISTS, note = "stond er al, niet aangeraakt") }
                Step.EXISTS
            }
        } catch (e: Throwable) {
            if (stopping) {
                set { it.copy(step = Step.IDLE, note = "gestopt", progress = 0f) }
                return Step.IDLE
            }
            if (e !is YoutubeDLException) log(e.stackTraceToString().take(3000))
            log("mislukt '${t.title}': ${e.message?.lines()?.filter { it.isNotBlank() }?.takeLast(6)?.joinToString("\n") ?: e}")
            set { it.copy(step = Step.FAILED, note = e.message?.lines()?.lastOrNull { it.isNotBlank() } ?: e.toString()) }
            return Step.FAILED
        } finally {
            currentProcess = null
            // Halve downloads en tussenbestanden (.part, .webm, .ytdl) van dit nummer weghalen.
            videoId?.let { id -> work.listFiles()?.filter { it.name.startsWith(id) }?.forEach { it.delete() } }
        }
    }

    companion object {
        private const val PENDING = "pending:"
        private const val FRESH_DAYS = 7
        /** Na hoeveel dagen we een nummer zonder (getimede) songtekst opnieuw proberen bij LRCLIB. */
        private const val LYRICS_RETRY_DAYS = 14
        private const val LOOSE = "loose"

        const val ACTION_FRESH = "app.vibessync.FRESH"
        const val EXTRA_SINCE = "since"
        const val EXTRA_LINKS = "links"
        const val EXTRA_NAMES = "names"

        fun linkArg(l: SpLink) = "${l.kind.path}:${l.id}"
        fun parseLinkArg(s: String): SpLink? {
            val kind = Kind.entries.firstOrNull { it.path == s.substringBefore(':') } ?: return null
            return SpLink(kind, s.substringAfter(':').takeIf { it.isNotEmpty() } ?: return null)
        }

        /** Tikken op een melding: de app openen op wat er sinds [since] binnenkwam. */
        fun freshIntent(ctx: Context, code: Int, since: Long, links: Collection<SpLink>): android.app.PendingIntent =
            android.app.PendingIntent.getActivity(
                ctx, code,
                android.content.Intent(ctx, MainActivity::class.java)
                    .setAction(ACTION_FRESH)
                    .putExtra(EXTRA_SINCE, since)
                    .putExtra(EXTRA_LINKS, links.map(::linkArg).toTypedArray())
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
            )
        fun safe(s: String) = s.replace(Regex("""[\\/:*?"<>|]"""), "").replace(Regex("""\s+"""), " ").trim().take(120)
        fun time(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }
    }
}
