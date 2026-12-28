package app.vibessync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Houdt de app in leven zolang er gedownload wordt, ook als je naar een andere app gaat of het
 * scherm uitzet, en toont de voortgang in een melding.
 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watch: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var lastUpdate = 0L
    private var lastStart = 0
    private val nm get() = getSystemService(NotificationManager::class.java)
    private val sync get() = (application as App).sync

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            sync.stopAll()
            return START_NOT_STICKY
        }
        lastStart = startId
        ensureChannel()
        startForeground(ID_PROGRESS, progress(sync.ui.value.batch), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (wake == null) {
            // Zonder dit valt de telefoon met het scherm uit in slaap en stopt het downloaden.
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VibesSync:download")
                .apply { acquire(3 * 60 * 60 * 1000L) }
        }
        if (watch == null) {
            watch = scope.launch {
                sync.ui.map { it.batch }.distinctUntilChanged().collect { b ->
                    when {
                        b == null -> {}
                        b.over -> finish(b)
                        // Niet vaker dan twee keer per seconde bijwerken; Android slaat te snelle updates over.
                        System.currentTimeMillis() - lastUpdate > 500 -> {
                            lastUpdate = System.currentTimeMillis()
                            nm.notify(ID_PROGRESS, progress(b))
                        }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun finish(b: Batch) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (b.total > 0) nm.notify(ID_DONE, done(b))
        // Alleen stoppen als er intussen geen nieuwe reeks is gestart.
        stopSelf(lastStart)
    }

    override fun onDestroy() {
        wake?.takeIf { it.isHeld }?.release()
        wake = null
        scope.cancel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Downloaden", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Voortgang van het downloaden"
                    setShowBadge(false)
                },
            )
        }
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun progress(b: Batch?): Notification {
        val stop = PendingIntent.getService(
            this, 1, Intent(this, DownloadService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentIntent(openApp())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .addAction(Notification.Action.Builder(null, "Stoppen", stop).build())
        if (b == null) return builder.setContentTitle("Downloaden…").setProgress(0, 0, true).build()
        val nr = (b.finished + 1).coerceAtMost(b.total)
        // Voortgang over de hele reeks, inclusief het stuk van het huidige nummer.
        val max = b.total * 100
        val now = (b.finished * 100 + (b.progress * 100).toInt()).coerceAtMost(max)
        return builder
            .setContentTitle("${b.name} · $nr van ${b.total}")
            .setContentText(b.current ?: "Klaarzetten…")
            .setProgress(max, now, b.current == null)
            .build()
    }

    private fun done(b: Batch): Notification {
        val parts = buildList {
            add("${b.done} binnen")
            if (b.notFound > 0) add("${b.notFound} niet gevonden")
            if (b.failed > 0) add("${b.failed} mislukt")
            if (b.stopped) add("gestopt")
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(if (b.stopped) "${b.name} gestopt" else "${b.name} klaar")
            .setContentText(parts.joinToString(" · "))
            // Tikken opent de playlist met bovenaan wat er net binnenkwam.
            .setContentIntent(if (b.links.isEmpty()) openApp() else Sync.freshIntent(this, 10, b.started, b.links))
            .setAutoCancel(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "downloads"
        private const val ID_PROGRESS = 1
        private const val ID_DONE = 2
        private const val ACTION_STOP = "app.vibessync.STOP"

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, DownloadService::class.java))
        }
    }
}
