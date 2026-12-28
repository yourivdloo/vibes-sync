package app.vibessync

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Elke nacht bijwerken. De app draait dan niet zelf: hij laat bij Android een taak achter ("vanaf
 * 3:00, op wifi en aan de lader"). Android start de app op dat moment op de achtergrond, voert de
 * taak uit en sluit hem weer. Zijn de voorwaarden om 3:00 niet vervuld, dan wacht Android tot ze
 * dat wel zijn. Is een nacht gemist, dan wordt hij ingehaald zodra het weer kan.
 */
object AutoSync {
    private const val NIGHTLY = "nachtelijk-bijwerken"
    private const val FOLLOW_UP = "nachtelijk-vervolg"
    private const val HOUR = 3
    private const val BASE = "nightlyBase"

    private val constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.UNMETERED)
        .setRequiresCharging(true)
        .setRequiresBatteryNotLow(true)
        .build()

    /**
     * Zet de planning goed: de eerste 3:00 na de vorige ronde (of na het aanzetten). Ligt die al in
     * het verleden, dan zo snel mogelijk. Veilig om vaak aan te roepen; verschuift niets.
     */
    fun schedule(ctx: Context, on: Boolean) {
        val wm = WorkManager.getInstance(ctx)
        if (!on) {
            wm.cancelUniqueWork(NIGHTLY)
            wm.cancelUniqueWork(FOLLOW_UP)
            return
        }
        // Geen "flex"-venster: daarmee viel de eerste ronde pas een dag later, en schoof elke ronde op.
        val request = PeriodicWorkRequestBuilder<AutoSyncWorker>(24, TimeUnit.HOURS)
            .setConstraints(constraints)
            .setNextScheduleTimeOverride(nextRun(ctx))
            .build()
        wm.enqueueUniquePeriodicWork(NIGHTLY, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    /** Vanaf nu tellen: aangezet, of een ronde is net begonnen. De volgende is dan de eerstvolgende 3:00. */
    fun markBase(ctx: Context, at: Long = System.currentTimeMillis()) {
        prefs(ctx).edit().putLong(BASE, at).apply()
    }

    fun nextRun(ctx: Context): Long = nextNight(prefs(ctx).getLong(BASE, System.currentTimeMillis()), HOUR)

    /** Was er niet genoeg tijd, dan gaat hij zo snel mogelijk (onder dezelfde voorwaarden) verder. */
    fun followUp(ctx: Context) {
        val request = OneTimeWorkRequestBuilder<AutoSyncWorker>().setConstraints(constraints).build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(FOLLOW_UP, ExistingWorkPolicy.REPLACE, request)
    }

    /** Mag Android de app op de achtergrond starten? Zonder uitzondering kan de nachtronde worden uitgesteld. */
    fun backgroundAllowed(ctx: Context): Boolean =
        ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)

    /** Voor de log: hoe Android de app op de achtergrond behandelt. */
    fun backgroundState(ctx: Context): String {
        val exempt = backgroundAllowed(ctx)
        val bucket = when (ctx.getSystemService(UsageStatsManager::class.java).appStandbyBucket) {
            UsageStatsManager.STANDBY_BUCKET_ACTIVE -> "actief"
            UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> "vaak"
            UsageStatsManager.STANDBY_BUCKET_FREQUENT -> "regelmatig"
            UsageStatsManager.STANDBY_BUCKET_RARE -> "zelden"
            UsageStatsManager.STANDBY_BUCKET_RESTRICTED -> "beperkt"
            else -> "uitgezonderd"
        }
        val restricted = ctx.getSystemService(ActivityManager::class.java).isBackgroundRestricted
        return "accu-uitzondering ${if (exempt) "ja" else "nee"}, standby-groep $bucket" +
            if (restricted) ", achtergrond geblokkeerd" else ""
    }

    /** Voor de log: wat er bij Android gepland staat. Alleen buiten de hoofdthread. */
    fun plannedState(ctx: Context): String = runCatching {
        val info = WorkManager.getInstance(ctx).getWorkInfosForUniqueWork(NIGHTLY).get().firstOrNull()
            ?: return@runCatching "niets gepland"
        val at = info.nextScheduleTimeMillis.takeIf { it in 1 until Long.MAX_VALUE }?.let { stamp(it) } ?: "?"
        "${info.state.name.lowercase()}, vanaf $at"
    }.getOrElse { "onbekend (${it.message})" }

    fun stamp(ms: Long): String = SimpleDateFormat("d MMM HH:mm", Locale.forLanguageTag("nl")).format(Date(ms))

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("sync", Context.MODE_PRIVATE)
}

/** De eerste [hour]:00 na [after] (lokale tijd). */
fun nextNight(after: Long, hour: Int): Long {
    val c = Calendar.getInstance().apply {
        timeInMillis = after
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    if (c.timeInMillis <= after) c.add(Calendar.DAY_OF_MONTH, 1)
    return c.timeInMillis
}

/**
 * Regels van de nachtronde, ook op de telefoon bewaard: de app wordt daarna door Android afgesloten,
 * en zo zie je de volgende keer in de log wat er gebeurd is.
 */
object NightLog {
    private fun file(ctx: Context) = File(ctx.filesDir, "nacht-log.txt")

    @Synchronized
    fun append(ctx: Context, line: String) {
        runCatching {
            val f = file(ctx)
            val stamp = SimpleDateFormat("d MMM HH:mm:ss", Locale.forLanguageTag("nl")).format(Date())
            f.appendText("$stamp  ${line.take(600)}\n")
            if (f.length() > 96_000) f.writeText(f.readLines().takeLast(400).joinToString("\n", postfix = "\n"))
        }
    }

    @Synchronized
    fun read(ctx: Context): List<String> = runCatching { file(ctx).takeIf { it.exists() }?.readLines() }.getOrNull().orEmpty()
}

/**
 * Na het opnieuw opstarten van de telefoon. WorkManager zet de planning zelf terug; dit schrijft het
 * alleen in de nachtlog, zodat te zien is of Android de app na een herstart nog mag starten.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val on = ctx.getSharedPreferences("sync", Context.MODE_PRIVATE).getBoolean("nightly", false)
        if (!on) return
        NightLog.append(ctx, "telefoon opgestart, planning hersteld (volgende ronde vanaf ${AutoSync.stamp(AutoSync.nextRun(ctx))})")
        AutoSync.schedule(ctx, true)
    }
}

class AutoSyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as App
        if (!app.getSharedPreferences("sync", Context.MODE_PRIVATE).getBoolean("nightly", false)) return Result.success()
        // Meteen de volgende nacht vastleggen, ook als deze ronde onderbroken wordt.
        AutoSync.markBase(app)
        AutoSync.schedule(app, true)
        NightLog.append(app, "nacht: gestart door Android (${AutoSync.backgroundState(app)}; volgende ronde vanaf ${AutoSync.stamp(AutoSync.nextRun(app))})")
        try {
            // Android geeft een achtergrondtaak ongeveer 10 minuten; we stoppen ruim op tijd.
            val res = app.sync.autoSync(System.currentTimeMillis() + 8 * 60_000L)
            if (res.downloaded > 0 || res.failed > 0 || res.notFound > 0) notify(app.sync, res)
            if (res.remaining > 0) AutoSync.followUp(applicationContext)
            return Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Android stopte de ronde (bijvoorbeeld van de lader af of geen wifi meer): later verder.
            NightLog.append(app, "nacht: onderbroken door Android (reden $stopReason), gaat later verder")
            AutoSync.followUp(applicationContext)
            throw e
        } catch (e: Throwable) {
            NightLog.append(app, "nacht: mislukt: ${e.stackTraceToString().take(1500)}")
            return Result.success()
        }
    }

    private fun notify(sync: Sync, r: Sync.AutoResult) {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel("nightly") == null) {
            nm.createNotificationChannel(NotificationChannel("nightly", "Elke nacht bijwerken", NotificationManager.IMPORTANCE_LOW))
        }
        // Staat de melding van een eerdere ronde (vannacht) er nog, dan vullen we die aan in plaats van
        // hem te vervangen: tikken toont dan alles wat sinds die ronde binnenkwam.
        val prev = nm.activeNotifications.firstOrNull { it.id == ID }?.notification?.extras
        val since = prev?.getLong(Sync.EXTRA_SINCE, 0L)?.takeIf { it > 0 } ?: r.started
        val links = (prev?.getStringArray(Sync.EXTRA_LINKS)?.mapNotNull(Sync::parseLinkArg).orEmpty() + r.links).distinct()
        val names = (prev?.getStringArray(Sync.EXTRA_NAMES)?.toList().orEmpty() + r.lists).distinct()
        val fresh = sync.freshCount(since)
        val parts = buildList {
            if (fresh > 0) add("$fresh nieuw")
            if (r.notFound > 0) add("${r.notFound} niet gevonden")
            if (r.failed > 0) add("${r.failed} mislukt")
            if (r.remaining > 0) add("${r.remaining} volgen nog")
        }
        val open = if (links.isEmpty()) PendingIntent.getActivity(
            applicationContext, 0, Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        ) else Sync.freshIntent(applicationContext, 11, since, links)
        val n = Notification.Builder(applicationContext, "nightly")
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("Vibes Sync heeft bijgewerkt")
            .setContentText(parts.joinToString(" · ") + if (names.isNotEmpty()) " · ${names.joinToString()}" else "")
            .setContentIntent(open)
            .addExtras(android.os.Bundle().apply {
                putLong(Sync.EXTRA_SINCE, since)
                putStringArray(Sync.EXTRA_LINKS, links.map(Sync::linkArg).toTypedArray())
                putStringArray(Sync.EXTRA_NAMES, names.toTypedArray())
            })
            .setAutoCancel(true)
            .build()
        nm.notify(ID, n)
    }

    private companion object {
        const val ID = 3
    }
}
