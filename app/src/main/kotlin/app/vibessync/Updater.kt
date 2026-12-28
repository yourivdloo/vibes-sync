package app.vibessync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Houdt de app zelf bij: kijkt bij het openen op GitHub of er een nieuwere versie is en
 * installeert die op jouw "Bijwerken". Zo hoeven er geen APK's meer via WhatsApp rond.
 * De versie staat in de tag van de release ("v<versionCode>"), de APK als bijlage.
 */
object Updater {
    private const val REPO = "yourivdloo/vibes-sync"
    private const val CHECK_EVERY_MS = 60 * 60_000L

    data class Update(val code: Long, val name: String, val url: String, val size: Long, val notes: String)

    sealed interface State {
        data object Idle : State
        data class Available(val u: Update) : State
        data class Downloading(val u: Update, val progress: Float) : State
        data class NeedPermission(val u: Update, val file: File) : State
        data class Failed(val u: Update, val message: String) : State
    }

    val state = MutableStateFlow<State>(State.Idle)
    private val main = Handler(Looper.getMainLooper())
    private var lastCheck = 0L
    /** Op "Later" getikt: deze versie niet nog eens vragen tot de app opnieuw start. */
    private var skipped = -1L

    private fun current(ctx: Context): Long = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    fun check(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastCheck < CHECK_EVERY_MS || state.value != State.Idle) return
        lastCheck = now
        val app = ctx.applicationContext
        Thread {
            val u = runCatching { latest() }.getOrNull() ?: return@Thread
            if (u.code > current(app) && u.code != skipped) main.post { if (state.value == State.Idle) state.value = State.Available(u) }
        }.start()
    }

    private fun latest(): Update? {
        val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 10_000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "Vibes-updater")
        try {
            if (c.responseCode != 200) return null
            val o = JSONObject(c.inputStream.use { String(it.readBytes(), Charsets.UTF_8) })
            val code = o.optString("tag_name").removePrefix("v").toLongOrNull() ?: return null
            val assets = o.optJSONArray("assets") ?: return null
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.optString("name").endsWith(".apk") } ?: return null
            return Update(code, o.optString("name").ifBlank { "v$code" }, apk.getString("browser_download_url"), apk.optLong("size"), o.optString("body").trim())
        } finally {
            c.disconnect()
        }
    }

    fun later() {
        (state.value as? State.Available)?.let { skipped = it.u.code }
        (state.value as? State.Failed)?.let { skipped = it.u.code }
        (state.value as? State.NeedPermission)?.let { skipped = it.u.code }
        state.value = State.Idle
    }

    fun install(ctx: Context) {
        val app = ctx.applicationContext
        when (val s = state.value) {
            is State.Available -> download(app, s.u)
            is State.Failed -> download(app, s.u)
            is State.NeedPermission -> open(app, s.u, s.file)
            else -> {}
        }
    }

    private fun download(app: Context, u: Update) {
        state.value = State.Downloading(u, 0f)
        Thread {
            try {
                val dir = File(app.cacheDir, "update").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                val file = File(dir, "update-${u.code}.apk")
                var url = u.url
                var c: HttpURLConnection
                // GitHub stuurt door naar zijn opslag; zelf volgen.
                while (true) {
                    c = URL(url).openConnection() as HttpURLConnection
                    c.instanceFollowRedirects = false
                    c.connectTimeout = 15_000; c.readTimeout = 30_000
                    c.setRequestProperty("User-Agent", "Vibes-updater")
                    if (c.responseCode in 300..399) { url = URL(URL(url), c.getHeaderField("Location")).toString(); c.disconnect(); continue }
                    break
                }
                if (c.responseCode != 200) error("HTTP ${c.responseCode}")
                val total = c.contentLengthLong.takeIf { it > 0 } ?: u.size
                c.inputStream.use { input ->
                    file.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var lastPost = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0 && done - lastPost > 256 * 1024) {
                                lastPost = done
                                val p = done.toFloat() / total
                                main.post { state.value = State.Downloading(u, p) }
                            }
                        }
                    }
                }
                c.disconnect()
                main.post { open(app, u, file) }
            } catch (e: Exception) {
                main.post { state.value = State.Failed(u, "Downloaden mislukt (${e.message}). Probeer het later nog eens.") }
            }
        }.start()
    }

    private fun open(app: Context, u: Update, file: File) {
        // Android vraagt één keer of deze app andere apps (zijn eigen update) mag installeren.
        if (!app.packageManager.canRequestPackageInstalls()) {
            state.value = State.NeedPermission(u, file)
            return
        }
        val uri = FileProvider.getUriForFile(app, app.packageName + ".updates", file)
        app.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        state.value = State.Idle
    }

    fun openPermission(ctx: Context) {
        ctx.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

/** De vraag "Nieuwe versie" met voortgang. Zet hem ergens binnen het thema van de app. */
@Composable
fun UpdateDialog() {
    val ctx = LocalContext.current
    val s by Updater.state.collectAsState()
    when (val st = s) {
        Updater.State.Idle -> {}
        is Updater.State.Available -> AlertDialog(
            onDismissRequest = Updater::later,
            title = { Text("Nieuwe versie") },
            text = {
                Column {
                    Text("Er is een nieuwe versie (${st.u.name}, ${st.u.size / 1_000_000} MB).")
                    if (st.u.notes.isNotBlank()) Text(st.u.notes.take(600), modifier = Modifier.padding(top = 10.dp))
                }
            },
            confirmButton = { TextButton(onClick = { Updater.install(ctx) }) { Text("Bijwerken") } },
            dismissButton = { TextButton(onClick = Updater::later) { Text("Later") } },
        )
        is Updater.State.Downloading -> AlertDialog(
            onDismissRequest = {},
            title = { Text("Bijwerken…") },
            text = { LinearProgressIndicator(progress = { st.progress }, modifier = Modifier.fillMaxWidth()) },
            confirmButton = {},
        )
        is Updater.State.NeedPermission -> AlertDialog(
            onDismissRequest = Updater::later,
            title = { Text("Nog één keer toestaan") },
            text = { Text("Android vraagt of deze app zijn eigen updates mag installeren. Zet het schakelaartje aan, kom terug en tik op Installeren.") },
            confirmButton = {
                TextButton(onClick = { Updater.install(ctx) }) { Text("Installeren") }
            },
            dismissButton = { TextButton(onClick = { Updater.openPermission(ctx) }) { Text("Toestaan") } },
        )
        is Updater.State.Failed -> AlertDialog(
            onDismissRequest = Updater::later,
            title = { Text("Bijwerken lukte niet") },
            text = { Text(st.message) },
            confirmButton = { TextButton(onClick = { Updater.install(ctx) }) { Text("Opnieuw") } },
            dismissButton = { TextButton(onClick = Updater::later) { Text("Later") } },
        )
    }
}
