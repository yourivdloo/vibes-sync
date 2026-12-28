@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.vibessync

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.materialIcon
import androidx.compose.material.icons.materialPath
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Done
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class App : Application() {
    val sync by lazy { Sync(this) }

    override fun onCreate() {
        super.onCreate()
        // Crasht de app toch, dan bewaren we de foutmelding en tonen we die bij de volgende start.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                java.io.File(filesDir, "crash.txt").writeText("${java.util.Date()} op thread ${t.name}\n${e.stackTraceToString()}")
            }
            previous?.uncaughtException(t, e)
        }
    }

    companion object {
        fun lastCrash(ctx: android.content.Context): String? =
            java.io.File(ctx.filesDir, "crash.txt").takeIf { it.exists() }?.readText()

        fun clearCrash(ctx: android.content.Context) {
            java.io.File(ctx.filesDir, "crash.txt").delete()
        }
    }
}

private val Bg = Color(0xFF0F0F13)
private val Surface1 = Color(0xFF1A1A21)
private val Surface2 = Color(0xFF26262F)
private val Accent = Color(0xFF4C8DFF)
private val Good = Color(0xFF2E9E5B)
private val Warn = Color(0xFFE0A040)
private val Bad = Color(0xFFD64545)
private val TextDim = Color(0xFF9A9AA6)

class MainActivity : ComponentActivity() {
    // Tekst plus volgnummer: zo werkt dezelfde link nog een keer delen ook.
    private val incoming = mutableStateOf<Pair<String, Long>?>(null)
    private var shares = 0L

    private val pickRoot = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            (application as App).sync.setRoot(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Voor de melding met voortgang tijdens het downloaden.
        // Meldingen voor de voortgang; muziek lezen om bestanden ook aan hun tags te herkennen.
        val wanted = if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(android.Manifest.permission.POST_NOTIFICATIONS, android.Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = wanted.filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
        // Na draaien van het scherm niet opnieuw de melding afhandelen.
        if (savedInstanceState == null) handle(intent)
        val sync = (application as App).sync
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Bg, surface = Bg)) {
                SyncScreen(
                    sync, incoming.value, onPickRoot = ::chooseRoot, onCopy = ::copy, onSpotify = ::openSpotify, onPaste = ::paste,
                    onPlayer = ::openPlayer, onAllowBackground = ::allowBackground,
                )
                UpdateDialog()
            }
        }
    }

    /** Opent de Spotify-app, of de webversie als die app er niet is. */
    private fun openSpotify() {
        val app = packageManager.getLaunchIntentForPackage("com.spotify.music")
        try {
            startActivity(app ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://open.spotify.com")))
        } catch (e: Exception) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://open.spotify.com")))
        }
    }


    /** Opent Vibes MP3, of anders je muziekapp (Android vraagt welke als je er meerdere hebt). */
    private fun openPlayer() {
        packageManager.getLaunchIntentForPackage(VIBES_MP3)?.let { startActivity(it); return }
        try {
            startActivity(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MUSIC).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            (application as App).sync.showError("Geen muziekapp gevonden om te openen.")
        }
    }

    private fun chooseRoot() {
        // Begin in de map Music; je kunt vanaf daar elke andere map kiezen.
        val music = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Music")
        pickRoot.launch(music)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Mogen we nu muziek lezen, dan opnieuw inlezen zodat de tags meetellen.
        val audio = permissions.indexOfFirst { it.endsWith("READ_MEDIA_AUDIO") || it.endsWith("READ_EXTERNAL_STORAGE") }
        if (audio >= 0 && grantResults.getOrNull(audio) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            (application as App).sync.rescan(checkSpotify = false)
        }
    }

    // Terug in de app: kijken of er iets veranderd is (mappen, toestemming voor de achtergrond).
    override fun onStart() {
        super.onStart()
        Updater.check(this)
        (application as App).sync.onReturn()
    }

    // Wat er moet gebeuren als Android toestemming geeft (bijvoorbeeld "elke nacht" aanzetten).
    private var afterBackground: (() -> Unit)? = null

    private val askBackground = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val sync = (application as App).sync
        sync.checkBackground()
        val next = afterBackground ?: return@registerForActivityResult
        afterBackground = null
        // Alleen doorgaan als het echt mag; zei je nee, dan blijft de schakelaar uit.
        if (AutoSync.backgroundAllowed(this)) next()
        else android.widget.Toast.makeText(this, "Niet aangezet: zonder toestemming kan de app 's nachts niet bijwerken", android.widget.Toast.LENGTH_LONG).show()
    }

    /**
     * Mag de app al op de achtergrond starten, dan meteen [then]. Anders eerst Android's vraag;
     * [then] volgt alleen als je toestaat.
     */
    private fun allowBackground(then: (() -> Unit)?) {
        if (AutoSync.backgroundAllowed(this)) {
            then?.invoke()
            return
        }
        afterBackground = then
        try {
            askBackground.launch(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            askBackground.launch(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    // Naar een andere app of scherm uit: voorbeluisteren stopt.
    override fun onStop() {
        super.onStop()
        (application as App).sync.stopListening()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        if (intent?.action == Sync.ACTION_FRESH) {
            val since = intent.getLongExtra(Sync.EXTRA_SINCE, 0L)
            val links = intent.getStringArrayExtra(Sync.EXTRA_LINKS).orEmpty().mapNotNull(Sync::parseLinkArg)
            if (since > 0) (application as App).sync.openFresh(since, links)
            return
        }
        val text = intent?.takeIf { it.action == Intent.ACTION_SEND }?.getStringExtra(Intent.EXTRA_TEXT) ?: return
        if (isSpotify(text)) incoming.value = text to ++shares
    }

    private fun isSpotify(text: String) = Spotify.parseLink(text) != null || Spotify.isShortLink(text)

    // Het klembord wordt alleen gelezen als je op "Plakken" tikt; niet vanzelf bij het openen van de app.

    private fun paste(): String? =
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
            ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()

    private fun copy(text: String) {
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Vibes Sync", text))
    }
}

@Composable
private fun SyncScreen(
    sync: Sync,
    incoming: Pair<String, Long>?,
    onPickRoot: () -> Unit,
    onCopy: (String) -> Unit,
    onSpotify: () -> Unit,
    onPlayer: () -> Unit,
    onPaste: () -> String?,
    onAllowBackground: ((() -> Unit)?) -> Unit,
) {
    val ui by sync.ui.collectAsState()
    val ctx = LocalContext.current
    var crash by remember { mutableStateOf(App.lastCrash(ctx)) }
    var link by remember { mutableStateOf("") }
    var showLog by remember { mutableStateOf(false) }
    // Is een playlist geopend, dan het veld leegmaken: de kop laat zien welke het is, en de knop
    // staat weer op "Plakken" voor de volgende. Mislukt het openen, dan blijft je tekst staan.
    val openedId = ui.preview?.list?.id
    LaunchedEffect(openedId) { if (openedId != null) link = "" }
    LaunchedEffect(incoming) {
        val text = incoming?.first ?: return@LaunchedEffect
        // Staat deze playlist al open, dan hoeft er niets te gebeuren (en blijft het veld leeg).
        if (ui.preview?.list?.id == Spotify.parseLink(text)?.id) return@LaunchedEffect
        link = text
        sync.openLink(text)
    }
    LaunchedEffect(ui.freshSince) { if (ui.freshSince != null) showLog = false }
    BackHandler(enabled = showLog || ui.preview != null) {
        if (showLog) showLog = false else sync.closePreview()
    }

    val focus = LocalFocusManager.current
    var screen by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var field by remember { mutableStateOf<LayoutCoordinates?>(null) }
    Column(
        Modifier.fillMaxSize().background(Bg).systemBarsPadding().padding(horizontal = 16.dp)
            .onGloballyPositioned { screen = it }
            // Kijkt alleen mee (vóór de rest), zodat knoppen en scrollen gewoon blijven werken.
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val s = screen
                    val f = field?.takeIf { it.isAttached }
                    val inField = s != null && f != null && s.localBoundingBoxOf(f).contains(down.position)
                    if (!inField) focus.clearFocus()
                }
            },
    ) {
        Row(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Vibes Sync", color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, modifier = Modifier.weight(1f))
            // Snel naar Spotify om een link te delen of te kopiëren.
            Text(
                "Spotify ↗",
                color = Color.White,
                fontSize = 13.sp,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0xFF1DB954).copy(alpha = 0.22f))
                    .clickable(onClick = onSpotify).padding(horizontal = 10.dp, vertical = 7.dp),
            )
            // Naar de speler om te luisteren: Vibes MP3, of anders je muziekapp (gecheckt op het moment dat je tikt).
            Box(
                Modifier.padding(start = 8.dp).size(32.dp).clip(CircleShape).background(Accent.copy(alpha = 0.22f)).clickable(onClick = onPlayer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    androidx.compose.ui.res.painterResource(R.drawable.ic_player), "Speler openen",
                    tint = Color.White, modifier = Modifier.size(18.dp),
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            LinkBar(
                link = link,
                onChange = { link = it },
                onOpen = { focus.clearFocus(); if (link.isNotBlank()) sync.openLink(link) },
                modifier = Modifier.weight(1f).onGloballyPositioned { field = it },
            )
            Spacer(Modifier.width(8.dp))
            // Leeg veld: Plakken (plakt en opent). Gevuld: Openen. Vaste breedte, dus niets verspringt.
            Button(
                onClick = {
                    focus.clearFocus()
                    if (link.isBlank()) {
                        val pasted = onPaste()?.trim()?.takeIf { it.isNotEmpty() }
                        if (pasted == null) sync.showError("Je klembord is leeg. Kopieer eerst een link in Spotify.")
                        else { link = pasted; sync.openLink(pasted) }
                    } else {
                        sync.openLink(link)
                    }
                },
                enabled = !ui.loading,
                modifier = Modifier.height(54.dp).widthIn(min = 100.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.White, contentColor = Color.Black,
                    disabledContainerColor = Color.White.copy(alpha = 0.85f), disabledContentColor = Color.Black,
                ),
            ) {
                if (ui.loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.Black)
                else Text(if (link.isBlank()) "Plakken" else "Openen", fontWeight = FontWeight.SemiBold)
            }
        }
        LiveLine(ui, showLog) { showLog = !showLog }
        crash?.let { c ->
            Column(Modifier.fillMaxWidth().padding(top = 10.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFF3A1E22)).padding(12.dp)) {
                Text("De app crashte de vorige keer", color = Color.White, fontWeight = FontWeight.SemiBold)
                Text(c.lines().take(4).joinToString("\n"), color = Color(0xFFE8B4B4), fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 4, overflow = TextOverflow.Ellipsis)
                Row {
                    TextButton(onClick = { onCopy(c) }) { Text("Kopiëren") }
                    TextButton(onClick = { App.clearCrash(ctx); crash = null }) { Text("Wegklikken") }
                }
            }
        }
        ui.error?.let {
            Text(it, color = Bad, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp).clickable { sync.dismissError() })
        }

        val p = ui.preview
        when {
            showLog -> LogPanel(ui.tool, ui.log, onCopy, onClose = { showLog = false }, Modifier.weight(1f).padding(top = 4.dp))
            p != null -> PreviewView(p, ui, sync, onPickRoot, onAllowBackground, Modifier.weight(1f))
            else -> HomeView(ui, sync, onPickRoot, onAllowBackground, Modifier.weight(1f))
        }
        // Zolang er gedownload wordt, ook als je terug bent op het startscherm.
        ui.batch?.takeIf { !it.over && p?.rows?.any { r -> r.step.busy } != true }?.let { BatchBar(it, sync::stopAll) }
    }
}

/** Het linkveld: afgerond, met alleen een kruisje om leeg te maken als er iets in staat. Enter opent. */
@Composable
private fun LinkBar(
    link: String,
    onChange: (String) -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TextField(
        value = link,
        onValueChange = onChange,
        placeholder = { Text("Spotify-link", color = TextDim) },
        singleLine = true,
        trailingIcon = if (link.isEmpty()) null else {
            {
                IconButton(onClick = { onChange("") }, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.Close, "Leegmaken", tint = TextDim, modifier = Modifier.size(20.dp))
                }
            }
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { onOpen() }),
        shape = RoundedCornerShape(14.dp),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Surface1,
            unfocusedContainerColor = Surface1,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            cursorColor = Accent,
            focusedTextColor = Color.White,
            unfocusedTextColor = Color.White,
        ),
        modifier = modifier.heightIn(min = 54.dp),
    )
}

/**
 * Eén regel onder de zoekbalk die live laat zien wat de app doet (de laatste logregel).
 * Tik erop om de hele log uit te klappen. Vaste hoogte, dus er verspringt niets.
 */
@Composable
private fun LiveLine(ui: SyncUi, open: Boolean, onToggle: () -> Unit) {
    val busy = ui.loading || ui.scanning || ui.checking.isNotEmpty() || ui.batch?.over == false
    val dot = when {
        busy -> Accent
        ui.toolReady -> Good
        else -> TextDim
    }
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp).height(26.dp).clip(RoundedCornerShape(8.dp)).clickable(onClick = onToggle).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(dot))
        Text(
            ui.log.lastOrNull()?.lines()?.lastOrNull { it.isNotBlank() }?.trim() ?: ui.tool,
            color = TextDim, fontFamily = FontFamily.Monospace, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
        )
        Text(if (open) "Verbergen" else "Log", color = Accent, fontSize = 12.sp)
    }
}

/** Compacte schakelaar die past bij de rest van de app. */
@Composable
private fun MiniSwitch(checked: Boolean, onChange: (Boolean) -> Unit, dimmed: Boolean = false) {
    // Grijs: de keuze staat er nog, maar doet nu niets.
    val on = if (dimmed) Color(0xFF55555F) else Accent
    val track by androidx.compose.animation.animateColorAsState(if (checked) on else Color(0xFF3A3A46), label = "spoor")
    val x by androidx.compose.animation.core.animateDpAsState(if (checked) 18.dp else 3.dp, label = "knop")
    Box(
        Modifier.size(width = 38.dp, height = 23.dp).clip(RoundedCornerShape(50)).background(track)
            .then(if (dimmed) Modifier else Modifier.clickable { onChange(!checked) }),
    ) {
        Box(Modifier.padding(start = x, top = 3.dp).size(17.dp).clip(CircleShape).background(if (dimmed) Color(0xFFB0B0B8) else Color.White))
    }
}

/** Klein grijs kopje boven een groep, met eventueel iets rechts ervan. */
@Composable
private fun Label(text: String, topPadding: Int = 24, trailing: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(top = topPadding.dp, bottom = 8.dp).heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text.uppercase(), color = TextDim, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.2.sp, modifier = Modifier.weight(1f))
        trailing?.invoke()
    }
}

/** Een kaart met regels onder elkaar en dunne lijntjes ertussen. */
@Composable
private fun Card(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Surface1).padding(horizontal = 14.dp), content = content)
}

@Composable
private fun Line() = HorizontalDivider(color = Color.White.copy(alpha = 0.06f))

@Composable
private fun BatchBar(b: Batch, onStop: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 10.dp).clip(RoundedCornerShape(12.dp)).background(Surface1).padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("${b.name} · ${(b.finished + 1).coerceAtMost(b.total)} van ${b.total}", color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(b.current ?: "Klaarzetten…", color = TextDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            TextButton(onClick = onStop) { Text("Stoppen") }
        }
        LinearProgressIndicator(
            progress = { if (b.total == 0) 0f else ((b.finished + b.progress) / b.total).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        )
    }
}

// ---- Startscherm ----

@Composable
private fun HomeView(ui: SyncUi, sync: Sync, onPickRoot: () -> Unit, onAllowBackground: ((() -> Unit)?) -> Unit, modifier: Modifier) {
    val linked = ui.folders.filter { it.linked }
    val other = ui.folders.filter { !it.linked }
    var showOther by remember { mutableStateOf(false) }
    // Eén laadrondje tegelijk: getrokken = het rondje bovenaan, anders het kleine rondje in de kop.
    // Beide verdwijnen pas als inlezen én de controle bij Spotify klaar zijn.
    val busy = ui.scanning || ui.checking.isNotEmpty()
    var pulled by remember { mutableStateOf(false) }
    LaunchedEffect(busy) { if (!busy) pulled = false }
    PullToRefreshBox(isRefreshing = pulled && busy, onRefresh = { pulled = true; sync.rescan() }, modifier = modifier.fillMaxWidth()) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 6.dp, bottom = 24.dp)) {
        if (ui.rootLabel == null) {
            // Eerste keer: de hoofdmap kiezen is de enige stap, dus die staat bovenaan.
            item {
                Column(Modifier.fillMaxWidth().padding(top = 10.dp).clip(RoundedCornerShape(12.dp)).background(Surface1).padding(16.dp)) {
                    Text("Kies je muziekmap", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Vibes Sync zet elke playlist in een eigen map daarbinnen en herkent mappen die je met spotDL op de pc hebt gemaakt.",
                        color = TextDim, fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
                    )
                    Button(onClick = onPickRoot, shape = RoundedCornerShape(12.dp), colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black)) {
                        Text("Map kiezen", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            return@LazyColumn
        }
        item {
            Label("Playlists", topPadding = 18) {
                Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                    if (busy && !pulled) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = TextDim)
                    } else {
                        Icon(Icons.Rounded.Refresh, "Vernieuwen", tint = TextDim, modifier = Modifier.clip(CircleShape).clickable { sync.rescan() }.padding(4.dp))
                    }
                }
            }
        }
        if (linked.isEmpty() && !ui.scanning) {
            item {
                Text(
                    "Nog geen gekoppelde mappen. Deel een playlist vanuit Spotify of plak een link hierboven.",
                    color = TextDim, fontSize = 14.sp, modifier = Modifier.padding(vertical = 8.dp),
                )
            }
        }
        items(linked, key = { "l" + it.name }) { f ->
            val since = ui.freshSince
            val fresh = if (since == null) 0 else ui.fresh.count { it.at >= since && it.listId == f.snapshot?.link?.id }
            FolderRow(f, ui.live[f.name], f.name in ui.checking, fresh, ui.nightly) { sync.openFolder(f) }
        }
        if (other.isNotEmpty() || ui.looseInRoot > 0) {
            item {
                Box(Modifier.clip(RoundedCornerShape(8.dp)).clickable { showOther = !showOther }) {
                    Label("Andere mappen · ${other.size}") {
                        Icon(if (showOther) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown, null, tint = TextDim)
                    }
                }
                if (showOther) Text("Niet gekoppeld aan Spotify. Vibes Sync laat ze met rust.", color = TextDim, fontSize = 12.sp, modifier = Modifier.padding(bottom = 4.dp))
            }
            if (showOther) {
                items(other, key = { "o" + it.name }) { f ->
                    Text("${f.name} · ${f.audioCount} nummers", color = TextDim, fontSize = 14.sp, modifier = Modifier.padding(vertical = 6.dp))
                }
                if (ui.looseInRoot > 0) {
                    item {
                        Text("Losse nummers in de hoofdmap · ${ui.looseInRoot}", color = TextDim, fontSize = 14.sp, modifier = Modifier.padding(vertical = 6.dp))
                    }
                }
            }
        }
        item {
            Label("Instellingen")
            Card {
            ActionRow("Hoofdmap", ui.rootLabel, "Wijzigen", onPickRoot)
            Line()
            SettingRow(
                title = "Alleen via wifi",
                sub = "Op mobiele data vraagt de app eerst of het mag, met hoeveel MB het ongeveer kost.",
                checked = ui.wifiOnly,
                onChange = sync::setWifiOnly,
            )
            Line()
            SettingRow(
                title = "Elke nacht bijwerken",
                sub = "Rond 3:00 op wifi en aan de lader, alleen nieuwe nummers. " +
                    "Geldt voor playlists waar je het aanzet (${ui.folders.count { it.snapshot?.auto == true }})." +
                    (ui.lastNightly?.let { "\nLaatste keer: $it" } ?: ""),
                checked = ui.nightly,
                // Aanzetten zonder toestemming voor de achtergrond: meteen Android's vraag erachteraan.
                onChange = { on -> if (on) onAllowBackground { sync.setNightly(true) } else sync.setNightly(false) },
            )
            // Zonder deze toestemming stelt Android de nachtronde uit of slaat hij hem over.
            if (ui.nightly && !ui.backgroundAllowed) {
                Line()
                ActionRow("Op de achtergrond starten", "Nodig om elke nacht bij te werken", "Toestaan") { onAllowBackground(null) }
            }
            }
            Text(ui.tool, color = TextDim.copy(alpha = 0.6f), fontSize = 11.sp, modifier = Modifier.padding(top = 10.dp, start = 4.dp))
        }
    }
    }
}

@Composable
private fun ActionRow(title: String, sub: String, action: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = Color.White, fontSize = 15.sp)
            Text(sub, color = TextDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(action, color = Accent, fontSize = 14.sp)
    }
}

@Composable
private fun SettingRow(title: String, sub: String?, checked: Boolean, dimmed: Boolean = false, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .then(if (dimmed) Modifier else Modifier.clickable { onChange(!checked) })
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = if (dimmed) TextDim else Color.White, fontSize = 15.sp)
            sub?.let { Text(it, color = TextDim, fontSize = 12.sp) }
        }
        MiniSwitch(checked, onChange, dimmed)
    }
}

@Composable
private fun FolderRow(f: LocalFolder, live: Live?, checking: Boolean, fresh: Int, nightly: Boolean, onClick: () -> Unit) {
    val s = f.snapshot ?: return
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Naam en hoes zoals Spotify ze nu heeft (als die net zijn opgehaald), anders van de vorige sync.
        Cover(live?.cover ?: s.cover, Modifier.size(52.dp))
        Column(Modifier.padding(horizontal = 12.dp).weight(1f)) {
            Text((live?.name ?: s.name).ifBlank { f.name }, color = Color.White, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val source = if (s.origin == Origin.SPOTDL) "spotDL" else "Vibes Sync"
            Text("map ${f.name} · $source" + if (s.auto && nightly) " · elke nacht" else "", color = TextDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (fresh > 0) Text("$fresh net binnen", color = Accent, fontSize = 12.sp)
        }
        // Stand van de vorige keer met een draaiend rondje erbij zolang Spotify gecontroleerd wordt.
        val (label, color, icon) = when {
            live?.hidden == true && !checking -> Triple("niet openbaar", Warn, Icons.Rounded.Info)
            live != null && live.missing == 0 -> Triple("compleet", Good, Icons.Rounded.CheckCircle)
            live != null && live.missing == live.total -> Triple("nog niet gedownload", TextDim, null)
            live != null -> Triple("${live.missing} ontbreken", Warn, null)
            checking -> Triple("controleren", TextDim, null)
            // Nog niet bij Spotify gecontroleerd: zeg het in dezelfde woorden, op basis van de vorige sync.
            f.total > 0 && f.present >= f.total -> Triple("compleet", Good, Icons.Rounded.CheckCircle)
            f.present == 0 -> Triple("nog niet gedownload", TextDim, null)
            else -> Triple("${f.total - f.present} ontbreken", Warn, null)
        }
        Badge(label, color, if (checking) null else icon, spinner = checking)
    }
}

@Composable
private fun Badge(label: String, color: Color, icon: androidx.compose.ui.graphics.vector.ImageVector? = null, spinner: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (spinner) CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 2.dp, color = color)
        icon?.let { Icon(it, null, tint = color, modifier = Modifier.size(16.dp)) }
        Text(label, color = color, fontSize = 12.sp, modifier = Modifier.padding(start = 5.dp))
    }
}

// ---- Voorvertoning ----

@Composable
private fun PreviewView(p: Preview, ui: SyncUi, sync: Sync, onPickRoot: () -> Unit, onAllowBackground: ((() -> Unit)?) -> Unit, modifier: Modifier) {
    val list = p.list
    val d = p.diff
    val todo = p.rows.count { it.step == Step.IDLE || it.step == Step.FAILED || it.step == Step.NOT_FOUND }
    val busy = p.rows.count { it.step.busy }
    val done = p.rows.count { it.step == Step.DONE || it.step == Step.EXISTS }
    // "Al aanwezig" staat open, behalve als er iets te downloaden is (dan gaat de aandacht daarheen).
    // Zelf open- of dichtgeklapt? Dan blijft het zo zolang je in deze playlist bent.
    var presentChoice by remember(list.id) { mutableStateOf<Boolean?>(null) }
    val showPresent = presentChoice ?: (todo == 0 && busy == 0)
    var picking by remember(list.id) { mutableStateOf(false) }
    var askData by remember(list.id) { mutableStateOf(false) }
    // Eén nummer los downloaden op mobiele data: dit nummer, in plaats van alles.
    var askOne by remember(list.id) { mutableStateOf<Row?>(null) }
    // 128 kbps mp3 is ongeveer 1 MB per minuut.
    val toDownload = (askOne?.let { listOf(it) } ?: p.rows).filter { it.step == Step.IDLE || it.step == Step.FAILED || it.step == Step.NOT_FOUND }
    val mb = (toDownload.sumOf { it.track.durationMs } / 60_000.0 * 0.96).toInt().coerceAtLeast(if (toDownload.isEmpty()) 0 else 1)
    if (askData) {
        AlertDialog(
            onDismissRequest = { askData = false; askOne = null },
            containerColor = Surface1,
            title = { Text("Je zit niet op wifi", color = Color.White) },
            text = { Text("Dit kost ongeveer $mb MB aan mobiele data. Toch downloaden?", color = TextDim) },
            confirmButton = {
                TextButton(onClick = {
                    val one = askOne
                    askData = false; askOne = null
                    if (one != null) sync.downloadOne(one.track.uri) else sync.downloadMissing()
                }) { Text("Toch downloaden") }
            },
            dismissButton = { TextButton(onClick = { askData = false; askOne = null }) { Text("Wachten") } },
        )
    }
    val unique = list.tracks.size - d.duplicates
    if (picking) FolderPicker(p, unique, onPick = { sync.chooseTarget(it); picking = false }, onDismiss = { picking = false })
    ui.swap?.let { SwapDialog(it, sync) }

    // Geopend via de melding: wat sindsdien binnenkwam staat bovenaan (behalve wat al onder
    // "Gedownload" staat, omdat de reeks nog op dit scherm stond).
    val rowUris = p.rows.map { it.track.uri }.toSet()
    val freshUris = ui.freshSince?.let { since -> ui.fresh.filter { it.at >= since && it.listId == list.id }.map { it.uri }.toSet() }.orEmpty()
    val freshShown = list.tracks.filter { it.uri in freshUris && it.uri !in rowUris }.distinctBy { it.uri }
    var dupesOpen by remember(list.id) { mutableStateOf(true) }
    // Net gedownload staat onder "Gedownload" of "Net binnen"; niet ook nog eens onder "Al aanwezig".
    val doneUris = p.rows.filter { it.step == Step.DONE || it.step == Step.EXISTS }.map { it.track.uri }.toSet() + freshUris
    val presentShown = d.present.filter { it.uri !in doneUris }
    PullToRefreshBox(isRefreshing = ui.refreshing, onRefresh = sync::refreshPreview, modifier = modifier.fillMaxWidth()) {
    LazyColumn(Modifier.fillMaxSize(), state = rememberLazyListState(), contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
        item {
            Row(
                Modifier.clip(RoundedCornerShape(8.dp)).clickable { sync.closePreview() }.padding(vertical = 6.dp, horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, null, tint = TextDim, modifier = Modifier.size(18.dp))
                Text("Terug", color = TextDim, fontSize = 14.sp, modifier = Modifier.padding(start = 6.dp))
            }
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Cover(list.cover, Modifier.size(84.dp))
                Column(Modifier.padding(start = 14.dp).weight(1f)) {
                    Text(list.name, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        listOfNotNull(list.kind.label, list.subtitle.ifBlank { null }, "${list.tracks.size} nummers").joinToString(" · "),
                        color = TextDim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (freshShown.isNotEmpty()) Chip("${freshShown.size} net binnen", Accent)
                Chip("${d.missing.size} nieuw", if (d.missing.isEmpty()) TextDim else Accent)
                Chip("${d.present.size} al aanwezig", Good)
                if (d.removed.isNotEmpty()) Chip("${d.removed.size} uit Spotify", Warn)
                if (list.maybeCapped) Chip("max. 100 zichtbaar", Warn)
            }
            ui.undo?.takeIf { it.listId == list.id }?.let { u ->
                Row(
                    Modifier.fillMaxWidth().padding(top = 10.dp).clip(RoundedCornerShape(10.dp)).background(Surface1).padding(start = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${u.items.size} ${if (u.items.size == 1) "nummer" else "nummers"} weggehaald",
                        color = TextDim, fontSize = 13.sp, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = sync::undoRemove) { Text("Terugzetten") }
                }
            }

            // Staat alles er al maar is de map nog niet gekoppeld, dan is koppelen de enige stap.
            val onlyLink = todo == 0 && busy == 0 && d.target.kind != TargetKind.LINKED && list.kind != Kind.TRACK
            // Nog de stand van de vorige keer: eerst laten bijwerken, dan pas downloaden of koppelen.
            val waiting = (p.stale || ui.cached) && busy == 0 && ui.rootLabel != null && p.failed == null
            Button(
                onClick = when {
                    ui.rootLabel == null -> onPickRoot
                    busy > 0 -> sync::stopAll
                    onlyLink -> sync::linkFolder
                    else -> { { if (ui.wifiOnly && sync.onMeteredNetwork()) askData = true else sync.downloadMissing() } }
                },
                enabled = !waiting && p.failed == null && (todo > 0 || onlyLink || busy > 0 || ui.rootLabel == null),
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp).height(50.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
            ) {
                if (waiting) CircularProgressIndicator(Modifier.padding(end = 8.dp).size(16.dp), strokeWidth = 2.dp)
                Text(
                    when {
                        waiting -> "Kijken wat er nieuw is…"
                        // Ophalen lukte niet: niets doen op een oude lijst. Naar beneden trekken probeert opnieuw.
                        p.failed != null && busy == 0 -> p.failed.replaceFirstChar { it.uppercase() }
                        ui.rootLabel == null -> "Kies eerst een hoofdmap"
                        onlyLink -> "Alles staat erin · map koppelen"
                        busy > 0 -> "Stoppen · $done van ${p.rows.size} klaar"
                        todo > 0 -> (if (todo == 1) "1 nummer downloaden" else "$todo nummers downloaden") + " · ≈ $mb MB"
                        else -> "Alles staat erin"
                    },
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Text(
                "Verkeerde versie? Tik op een nummer.",
                color = TextDim, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp, bottom = 14.dp),
            )
            // Waar het heen gaat, en of hij elke nacht wordt bijgewerkt.
            Card {
            Column(Modifier.padding(vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        // Zelfde opbouw als "Elke nacht bijwerken": de map, met één vaste uitleg eronder.
                        Text("${ui.rootLabel ?: "Hoofdmap"} › ${d.target.folderName}", color = Color.White, fontSize = 15.sp)
                        Text(
                            when (list.kind) {
                                Kind.PLAYLIST -> "Lokale map waaraan deze Spotify-playlist gekoppeld is"
                                Kind.ALBUM -> "Lokale map waaraan dit Spotify-album gekoppeld is"
                                Kind.TRACK -> "Lokale map voor losse nummers"
                            },
                            color = TextDim, fontSize = 12.sp,
                        )
                        // Nieuwe map terwijl een andere map al veel van deze nummers heeft: dat wil je weten.
                        if (d.target.kind == TargetKind.NEW) d.options.firstOrNull()?.takeIf { it.present > 0 }?.let { o ->
                            Text("${o.present} staan al in ${o.folder.name}", color = Warn, fontSize = 12.sp)
                        }
                    }
                    if (busy == 0 && d.options.isNotEmpty()) {
                        Text(
                            "Wijzigen",
                            color = Accent, fontSize = 14.sp,
                            modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { picking = true }.padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                }
            }

            if (list.kind != Kind.TRACK) {
                Line()
                val snap = d.target.folder?.snapshot?.takeIf { it.link?.id == list.id }
                // Staat het in de instellingen uit, dan grijs en bevroren met je bewaarde keuze erin.
                // Weer aanzetten in de instellingen brengt alle keuzes per playlist terug.
                val off = !ui.nightly
                SettingRow(
                    title = "Elke nacht bijwerken",
                    sub = if (off) "Staat uit in de instellingen" else null,
                    checked = p.auto ?: (snap?.auto == true),
                    dimmed = off,
                    onChange = { on -> if (on) onAllowBackground { sync.setAuto(true) } else sync.setAuto(false) },
                )
            }
            // Songteksten gaan vanzelf: bij het openen, vanaf het startscherm en elke nacht.
            // Hier alleen de stand, en welke nummers er (nog) geen hebben.
            if (d.target.folder != null && d.present.isNotEmpty()) {
                LaunchedEffect(list.id, p.stale, d.target.folder.docId) { sync.autoLyrics() }
                val lr = ui.lyrics[list.id]
                var showAll by remember(list.id) { mutableStateOf(false) }
                Line()
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Songteksten", color = Color.White, fontSize = 15.sp)
                        Text(
                            when {
                                lr == null || !lr.known -> if (lr != null && lr.total > 0) "Kijken · ${lr.checked} van ${lr.total}" else "Kijken…"
                                lr.searching > 0 -> "${lr.has} van ${lr.total} hebben er een · zoeken naar ${lr.searching}"
                                lr.missing.isEmpty() -> "Alle ${lr.total} nummers hebben een songtekst"
                                else -> "${lr.has} van ${lr.total} hebben er een"
                            } + if (lr != null && lr.added > 0) " · ${lr.added} net toegevoegd" else "",
                            color = TextDim, fontSize = 12.sp,
                        )
                    }
                    if (lr == null || !lr.known || lr.searching > 0) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                }
                // Waarvoor niets te vinden was (pas als het zoeken klaar is, anders springt het lijstje).
                if (lr != null && lr.known && lr.searching == 0 && lr.missing.isNotEmpty()) {
                    val byUri = list.tracks.associateBy { it.uri }
                    val names = lr.missing.mapNotNull { byUri[it] }
                    Text("Geen songtekst gevonden", color = TextDim, fontSize = 12.sp, modifier = Modifier.padding(bottom = 4.dp))
                    (if (showAll) names else names.take(5)).forEach { tr ->
                        Text(
                            "${tr.title} · ${tr.artist}", color = Color.White.copy(alpha = 0.75f), fontSize = 13.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(vertical = 3.dp),
                        )
                    }
                    if (names.size > 5 && !showAll) Text(
                        "Nog ${names.size - 5} tonen", color = Accent, fontSize = 13.sp,
                        modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { showAll = true }.padding(vertical = 6.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                }
            }
            }
        }

        if (d.removed.isNotEmpty()) {
            item {
                Label("Uit Spotify gehaald · ${d.removed.size}") {
                    Text(
                        "Weghalen", color = Accent, fontSize = 13.sp,
                        modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = sync::removeConfirmed).padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
                Text("Gaat naar de prullenbak, 30 dagen terug te zetten.", color = TextDim, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
            }
            itemsIndexed(d.removed, key = { _, t -> "x" + t.id }) { i, t ->
                CardItem(i, d.removed.size) { SimpleRow(t.title, t.artist, dim = true) }
            }
        }
        if (freshShown.isNotEmpty()) {
            item {
                Label("Net binnen · ${freshShown.size}")
            }
            itemsIndexed(freshShown, key = { _, t -> "n" + t.uri }) { i, t ->
                val at = ui.fresh.lastOrNull { it.uri == t.uri && it.listId == list.id }?.at
                val note = at?.let { java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.forLanguageTag("nl")).format(java.util.Date(it)) }
                CardItem(i, freshShown.size) { SimpleRow(t.title, t.artist, dim = false, note = note, accent = true) { sync.openSwap(t) } }
            }
        }
        if (p.rows.isNotEmpty()) {
            section(if (todo > 0 || busy > 0) "Te downloaden" else "Gedownload")
            itemsIndexed(p.rows, key = { _, r -> "r" + r.track.uri }) { i, row ->
                // Los downloaden kan zodra de lijst bijgewerkt is; loopt er al een reeks, dan sluit het daar achteraan.
                val canOne = ui.rootLabel != null && !(p.stale || ui.cached) && p.failed == null
                val onDownload: (() -> Unit)? = if (canOne) {
                    { if (ui.wifiOnly && sync.onMeteredNetwork()) { askOne = row; askData = true } else sync.downloadOne(row.track.uri) }
                } else null
                CardItem(i, p.rows.size) { TrackRow(row, ui.listen, onListen = { sync.listenTrack(row.track) }, onDownload = onDownload) { sync.openSwap(row.track) } }
            }
        }
        if (d.dupes.isNotEmpty()) {
            item {
                Box(Modifier.clip(RoundedCornerShape(8.dp)).clickable { dupesOpen = !dupesOpen }) {
                    Label("Dubbel in de lijst · ${d.dupes.size}") {
                        Icon(if (dupesOpen) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown, null, tint = TextDim)
                    }
                }
            }
            if (dupesOpen) itemsIndexed(d.dupes, key = { _, du -> "d" + du.track.uri }) { i, du ->
                val where = du.entries.map { it.first }
                val note = "plek ${where.dropLast(1).joinToString()} en ${where.last()}" + if (du.differentIds) " · andere versies" else ""
                CardItem(i, d.dupes.size) {
                    SimpleRow(
                        du.track.title, du.track.artist, dim = false, note = note,
                        trailing = { ListenButton("track:${du.track.uri}", ui.listen) { sync.listenTrack(du.track) } },
                    ) { sync.openSwap(du.track) }
                }
            }
        }
        if (presentShown.isNotEmpty()) {
            item {
                Box(Modifier.clip(RoundedCornerShape(8.dp)).clickable { presentChoice = !showPresent }) {
                    Label("Al aanwezig · ${presentShown.size}") {
                        Icon(if (showPresent) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown, null, tint = TextDim)
                    }
                }
            }
            if (showPresent) itemsIndexed(presentShown, key = { _, t -> "p" + t.uri }) { i, t ->
                val file = d.target.folder?.let { Store.fileFor(it, t) }
                val note = file?.name?.takeIf { it != Store.fileName(t) }?.let { "bestand: $it" }
                CardItem(i, presentShown.size) { SimpleRow(t.title, t.artist, dim = false, note = note) { sync.openSwap(t) } }
            }
        }
    }
    }
}

/**
 * Eén regel in een lijst die als kaart is gegroepeerd: de eerste en laatste hebben ronde hoeken,
 * met dunne lijntjes ertussen. Zo zien de nummers eruit als iets waar je op kunt tikken.
 */
@Composable
private fun CardItem(index: Int, count: Int, content: @Composable () -> Unit) {
    val r = 12.dp
    val shape = RoundedCornerShape(
        topStart = if (index == 0) r else 0.dp, topEnd = if (index == 0) r else 0.dp,
        bottomStart = if (index == count - 1) r else 0.dp, bottomEnd = if (index == count - 1) r else 0.dp,
    )
    Column(Modifier.fillMaxWidth().clip(shape).background(Surface1)) {
        if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = Color.White.copy(alpha = 0.06f))
        content()
    }
}

private fun LazyListScope.section(title: String, note: String? = null) = item {
    Label(title + (note?.let { " · $it" } ?: ""))
}

@Composable
private fun Chip(text: String, color: Color) {
    Text(
        text, color = color, fontSize = 12.sp,
        modifier = Modifier.clip(RoundedCornerShape(7.dp)).background(color.copy(alpha = 0.14f)).padding(horizontal = 9.dp, vertical = 5.dp),
    )
}

@Composable
private fun SimpleRow(
    title: String,
    artist: String,
    dim: Boolean,
    note: String? = null,
    accent: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 9.dp, horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
    Column(Modifier.weight(1f)) {
        Text(title, color = if (dim) TextDim else Color.White, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(artist, color = TextDim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        // Herkend op iets anders dan de precieze naam: laat zien welk bestand het is.
        note?.let { Text(it, color = if (accent) Accent else TextDim.copy(alpha = 0.7f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
    trailing?.invoke()
    }
}

/** Rond knopje om een fragment van 20 seconden te horen: ▶, laadrondje, of ■ om te stoppen. */
@Composable
private fun ListenButton(key: String, listen: Listen?, onClick: () -> Unit) {
    val mine = listen != null && listen.plays(key)
    Box(
        Modifier.padding(start = 6.dp).size(34.dp).clip(CircleShape)
            .background(if (mine) Accent.copy(alpha = 0.25f) else Surface2).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        when {
            mine && listen.loading -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
            mine -> Box(Modifier.size(11.dp).clip(RoundedCornerShape(2.dp)).background(Color.White))
            else -> Icon(Icons.Rounded.PlayArrow, "Voorbeluisteren", tint = Color.White, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun DownloadButton(onClick: () -> Unit) {
    Box(
        Modifier.padding(start = 6.dp).size(34.dp).clip(CircleShape).background(Surface2).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(DownloadIcon, "Alleen dit nummer downloaden", tint = Color.White, modifier = Modifier.size(20.dp))
    }
}

/** Pijl omlaag op een streep; material-icons-core heeft geen downloadicoon. */
private val DownloadIcon: androidx.compose.ui.graphics.vector.ImageVector by lazy {
    materialIcon(name = "Vibes.Download") {
        materialPath {
            moveTo(11f, 4f); lineTo(13f, 4f); lineTo(13f, 12.17f); lineTo(15.59f, 9.59f); lineTo(17f, 11f)
            lineTo(12f, 16f); lineTo(7f, 11f); lineTo(8.41f, 9.59f); lineTo(11f, 12.17f); close()
            moveTo(5f, 18f); lineTo(19f, 18f); lineTo(19f, 20f); lineTo(5f, 20f); close()
        }
    }
}

@Composable
private fun TrackRow(row: Row, listen: Listen?, onListen: () -> Unit, onDownload: (() -> Unit)? = null, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 9.dp, horizontal = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(row.track.title, color = Color.White, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${row.track.artist} · ${Sync.time(row.track.durationMs)}",
                    color = TextDim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            StepBadge(row)
            // Horen welke versie de app neemt (of nam), voordat je eventueel een andere kiest.
            if (!row.step.busy && row.step != Step.NOT_FOUND) ListenButton("track:${row.track.uri}", listen, onListen)
            // Alleen dit nummer downloaden, zonder de rest van "Te downloaden" mee te nemen.
            val todo = row.step == Step.IDLE || row.step == Step.FAILED || row.step == Step.NOT_FOUND
            if (todo && onDownload != null) DownloadButton(onDownload)
        }
        if (row.step == Step.DOWNLOADING && row.progress > 0f) {
            LinearProgressIndicator(progress = { row.progress }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
        }
        row.pick?.let {
            Text(
                "YouTube Music: ${it.title} · ${it.artist} · ${Sync.time(it.durationMs)}",
                color = TextDim, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        if (row.note.isNotEmpty()) {
            Text(row.note, color = if (row.step == Step.FAILED) Bad else TextDim, fontSize = 11.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun StepBadge(row: Row) {
    when (row.step) {
        Step.IDLE -> {}
        Step.WAITING -> Badge("wacht", TextDim)
        Step.SEARCHING -> Badge("zoeken", Accent, spinner = true)
        Step.DOWNLOADING -> Badge("downloaden", Accent, spinner = true)
        Step.SAVING -> Badge("opslaan", Accent, spinner = true)
        Step.DONE -> Badge("klaar", Good, Icons.Rounded.CheckCircle)
        Step.EXISTS -> Badge("stond er al", Good, Icons.Rounded.Done)
        Step.NOT_FOUND -> Badge("niet gevonden", Warn, Icons.Rounded.Info)
        Step.FAILED -> Badge("mislukt", Bad, Icons.Rounded.Warning)
    }
}

// ---- Log ----

@Composable
private fun LogPanel(tool: String, log: List<String>, onCopy: (String) -> Unit, onClose: () -> Unit, modifier: Modifier) {
    val state = rememberLazyListState()
    LaunchedEffect(log.size) { if (log.isNotEmpty()) state.scrollToItem(log.size - 1) }
    Column(modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tool, color = TextDim, fontSize = 12.sp, modifier = Modifier.weight(1f).padding(start = 4.dp))
            Text(
                "Kopiëren", color = TextDim, fontSize = 12.sp,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { onCopy(log.joinToString("\n")) }.padding(8.dp),
            )
        }
        LazyColumn(
            Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(Surface1).padding(10.dp),
            state = state,
        ) {
            items(log.size) { i ->
                Text(log[i], color = Color(0xFFCFCFD8), fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun Cover(url: String?, modifier: Modifier) {
    val ctx = LocalContext.current
    // Al eerder getoond: meteen uit het geheugen, anders van de telefoon of internet.
    val img by produceState(Covers.cached(url), url) {
        if (value == null && url != null) value = withContext(Dispatchers.IO) { runCatching { Covers.load(ctx, url) }.getOrNull() }
    }
    Box(modifier.clip(RoundedCornerShape(8.dp)).background(Surface2)) {
        img?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
    }
}

/** Lijst met mappen om uit te kiezen, met per map hoeveel van de nummers er al in staan. */
@Composable
private fun FolderPicker(p: Preview, unique: Int, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Surface1,
        title = { Text("Kies een map", color = Color.White) },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                item {
                    OptionRow(
                        title = "Nieuwe map",
                        sub = "Niets staat erin; alles wordt gedownload",
                        selected = p.diff.target.kind == TargetKind.NEW,
                        enabled = true,
                    ) { onPick(Store.NEW_FOLDER) }
                }
                items(p.diff.options, key = { it.folder.name }) { o ->
                    val sub = when {
                        o.ownedBy != null -> "Hoort al bij ${o.ownedBy}"
                        o.present == 0 -> "Hier staat nog niets van in"
                        else -> "${o.present} van de $unique staan erin, ${unique - o.present} downloaden"
                    }
                    OptionRow(
                        title = o.folder.name,
                        sub = sub,
                        selected = p.diff.target.folder?.name == o.folder.name,
                        enabled = o.ownedBy == null,
                    ) { onPick(o.folder.name) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Sluiten") } },
    )
}

@Composable
private fun OptionRow(title: String, sub: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .background(if (selected) Accent.copy(alpha = 0.15f) else Color.Transparent)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (enabled) Color.White else TextDim, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, color = TextDim, fontSize = 12.sp)
        }
        if (selected) Icon(Icons.Rounded.Done, null, tint = Accent, modifier = Modifier.size(18.dp))
    }
}

/** Andere versie kiezen: de resultaten van YouTube Music, met hoeveel ze in lengte van Spotify afwijken. */
@Composable
private fun SwapDialog(sw: Swap, sync: Sync) {
    var query by remember(sw.track.uri) { mutableStateOf(sw.query) }
    val focus = LocalFocusManager.current
    val listen = sync.ui.collectAsState().value.listen
    AlertDialog(
        onDismissRequest = sync::closeSwap,
        containerColor = Surface1,
        title = { Text("Andere versie", color = Color.White) },
        text = {
            Column(Modifier.pointerInput(Unit) { detectTapGestures { focus.clearFocus() } }) {
                Text("${sw.track.artist} – ${sw.track.title}", color = Color.White, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    "Spotify: ${Sync.time(sw.track.durationMs)}" +
                        (sw.inFolder?.let { " · kiezen vervangt het huidige bestand" } ?: ""),
                    color = TextDim, fontSize = 12.sp,
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus(); sync.searchSwap(query) }),
                    trailingIcon = {
                        Row(Modifier.padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (query.isNotEmpty()) {
                                IconButton(onClick = { query = "" }, modifier = Modifier.size(36.dp)) {
                                    Icon(Icons.Rounded.Close, "Leegmaken", tint = TextDim, modifier = Modifier.size(18.dp))
                                }
                            }
                            Text(
                                "Zoek", color = Accent, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { focus.clearFocus(); sync.searchSwap(query) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                    shape = RoundedCornerShape(10.dp),
                )
                // Het bestand in de map als keuze in de lijst, als de app niet weet welke YouTube-versie het is.
                // Weet hij dat wel, dan is die versie in de lijst de geselecteerde en speelt ▶ daar het bestand.
                val file = sw.inFolder
                val fileKey = file?.let { "file:${it.docId}" }
                val fileFirst = file != null && sw.current == null
                LazyColumn(Modifier.heightIn(max = 420.dp).padding(top = 6.dp)) {
                    if (fileFirst) item(key = "bestand") {
                        VersionRow(
                            cover = null,
                            title = file!!.title ?: file.name.substringBeforeLast('.'),
                            sub = listOfNotNull(file.artist, "in je map", file.durationMs.takeIf { it > 0 }?.let { Sync.time(it) }).joinToString(" · "),
                            durationMs = file.durationMs,
                            trackMs = sw.track.durationMs,
                            selected = true,
                            trailing = { ListenButton(fileKey!!, listen) { sync.listenFile(file) } },
                            onClick = null,
                        )
                    }
                    when {
                        sw.loading -> item(key = "laden") {
                            Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                            }
                        }
                        sw.error != null -> item(key = "fout") { Text(sw.error, color = Bad, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp)) }
                        sw.hits.isEmpty() -> item(key = "leeg") { Text("Niets gevonden. Probeer andere woorden.", color = TextDim, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp)) }
                        else -> items(sw.hits, key = { it.videoId }) { h ->
                            val selected = h.videoId == sw.current
                            VersionRow(
                                cover = h.thumb,
                                title = h.title,
                                sub = listOfNotNull(h.artist, h.album, Sync.time(h.durationMs)).joinToString(" · "),
                                durationMs = h.durationMs,
                                trackMs = sw.track.durationMs,
                                selected = selected,
                                trailing = {
                                    // Gekozen en al in de map: dan het bestand zelf laten horen (dat is wat je hebt).
                                    if (selected && file != null) ListenButton(fileKey!!, listen) { sync.listenFile(file) }
                                    else ListenButton("yt:${h.videoId}", listen) { sync.listenHit(h) }
                                },
                                onClick = if (selected) null else { { sync.pickVersion(h) } },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = sync::closeSwap) { Text("Sluiten") } },
    )
}

/**
 * Eén versie in "Andere versie". [selected]: dit is wat je nu hebt (of wat gedownload wordt): blauw
 * randje, niet tikbaar. De andere zijn tikbaar en vervangen de keuze.
 */
@Composable
private fun VersionRow(
    cover: String?,
    title: String,
    sub: String,
    durationMs: Long,
    trackMs: Long,
    selected: Boolean,
    trailing: @Composable () -> Unit,
    onClick: (() -> Unit)?,
) {
    val diff = if (durationMs > 0 && trackMs > 0) (durationMs - trackMs) / 1000 else null
    Row(
        Modifier.fillMaxWidth().padding(vertical = if (selected) 2.dp else 0.dp).clip(RoundedCornerShape(10.dp))
            .then(if (selected) Modifier.border(1.5.dp, Accent, RoundedCornerShape(10.dp)) else Modifier)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .background(if (selected) Accent.copy(alpha = 0.15f) else Color.Transparent)
            .padding(horizontal = 6.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (cover != null) Cover(cover, Modifier.size(40.dp))
        else Box(Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(Surface2), contentAlignment = Alignment.Center) {
            Icon(androidx.compose.ui.res.painterResource(R.drawable.ic_player), null, tint = TextDim, modifier = Modifier.size(18.dp))
        }
        Column(Modifier.padding(horizontal = 10.dp).weight(1f)) {
            Text(title, color = if (selected) Accent else Color.White, fontSize = 14.sp, fontWeight = if (selected) FontWeight.SemiBold else null, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, color = TextDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        diff?.let {
            val abs = kotlin.math.abs(it)
            Text(
                if (it >= 0) "+${Sync.time(abs * 1000)}" else "-${Sync.time(abs * 1000)}",
                color = when { abs <= 3 -> Good; abs <= 15 -> Warn; else -> Bad },
                fontSize = 12.sp,
            )
        }
        trailing()
    }
}

private const val VIBES_MP3 = "app.vibesmp3"
