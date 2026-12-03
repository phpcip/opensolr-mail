package com.opensolr.mail.sync

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.opensolr.mail.R
import com.opensolr.mail.data.AccountStore
import com.opensolr.mail.data.AppPrefs
import com.opensolr.mail.index.MailIndexer
import com.opensolr.mail.jmap.MailActions
import com.opensolr.mail.jmap.MailSync
import com.opensolr.mail.push.MailPush
import com.opensolr.mail.ui.AppLanguage
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch

/** Everything that runs in the background goes through WorkManager, so it survives the app being closed and waits for a network. */
object Work {

    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun runOps(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            "ops", ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<OpsWorker>().setConstraints(online)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build(),
        )
    }

    /** The accounts a push said changed since the last sync took them; [wantAll] for every account. */
    private val wanted = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var wantAll = false

    /**
     * A sync of [accountKey] (every account when null). Pushes come in bursts: a sync already waiting takes them all,
     * one under way looks again when it ends, so a burst is one or two syncs, never a chain of them.
     */
    fun syncNow(context: Context, accountKey: String? = null) {
        if (accountKey == null) wantAll = true else wanted += accountKey
        enqueueSync(context, ExistingWorkPolicy.KEEP)
    }

    private fun enqueueSync(context: Context, policy: ExistingWorkPolicy) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            "sync", policy,
            OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(online)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build(),
        )
    }

    /** What the next round syncs: null for every account (also when nothing was named, as for the periodic sync). */
    internal fun takeWanted(): Set<String>? {
        if (wantAll || wanted.isEmpty()) { wantAll = false; wanted.clear(); return null }
        val s = wanted.toSet()
        wanted.removeAll(s)
        return s
    }

    internal fun moreWanted() = wantAll || wanted.isNotEmpty()

    /** A push came while the sync was ending: one more after it. */
    internal fun syncAgain(context: Context) = enqueueSync(context, ExistingWorkPolicy.APPEND_OR_REPLACE)

    fun index(context: Context, continuation: Boolean = false) {
        if (AppPrefs(context).indexStopped) return
        WorkManager.getInstance(context).enqueueUniqueWork(
            "index", if (continuation) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<IndexWorker>().setConstraints(online)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 60, TimeUnit.SECONDS).build(),
        )
    }

    /** Mail queued for the index goes in at once: a run waiting out a retry delay is replaced, a running one takes the queue itself. Call off the main thread. */
    fun indexQueued(context: Context) {
        val prefs = AppPrefs(context)
        if (prefs.indexStopped || !prefs.signedIn) return
        if (com.opensolr.mail.data.MailDb.get(context).indexPending() == 0) {
            // nothing queued and the last pass found nothing left: no pass, no call to the index
            if (MailIndexer.resting(context)) return
            index(context); return
        }
        val infos = runCatching { WorkManager.getInstance(context).getWorkInfosForUniqueWork("index").get() }.getOrDefault(emptyList())
        if (infos.any { it.state == androidx.work.WorkInfo.State.RUNNING }) return
        WorkManager.getInstance(context).enqueueUniqueWork(
            "index", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<IndexWorker>().setConstraints(online)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 60, TimeUnit.SECONDS).build(),
        )
    }

    /** Starts the indexer now: a run waiting out a retry delay is replaced, a running one is left alone unless [force]. Call off the main thread. */
    fun indexNow(context: Context, force: Boolean = false) {
        AppPrefs(context).indexStopped = false
        val infos = runCatching { WorkManager.getInstance(context).getWorkInfosForUniqueWork("index").get() }.getOrDefault(emptyList())
        if (!force && infos.any { it.state == androidx.work.WorkInfo.State.RUNNING }) return
        // Expedited: the system starts it at once instead of when it sees fit.
        WorkManager.getInstance(context).enqueueUniqueWork(
            "index", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<IndexWorker>().setConstraints(online)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 60, TimeUnit.SECONDS).build(),
        )
    }

    /** The safety net under push: a sync every 15 minutes. */
    fun schedule(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "periodic", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).setConstraints(online).build(),
        )
    }

    /** Stops indexing now and keeps it stopped. */
    fun stopIndex(context: Context) {
        AppPrefs(context).indexStopped = true
        pauseIndex(context)
    }

    /** Ends the running pass without keeping indexing stopped. */
    fun pauseIndex(context: Context) {
        com.opensolr.mail.index.MailIndexer.stopRun()
        WorkManager.getInstance(context).cancelUniqueWork("index")
    }

    fun cancelAll(context: Context) {
        WorkManager.getInstance(context).cancelAllWork()
    }
}

class OpsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = if (MailActions(applicationContext).runQueue()) Result.success() else Result.retry()
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (AccountStore.get(ctx).all().isEmpty()) return Result.success()
        // rounds while pushes keep coming during the sync, a few at most
        val arrived = ArrayList<com.opensolr.mail.data.Message>()
        var rounds = 0
        do { arrived += MailSync(ctx).syncAll(Work.takeWanted()) } while (Work.moreWanted() && ++rounds < 4)
        Notifier.showNew(ctx, arrived)
        runCatching { Notifier.cancelGone(ctx) }
        runCatching { MailPush.ensure(ctx) }
        Work.indexQueued(ctx)
        if (Work.moreWanted()) Work.syncAgain(ctx)
        return Result.success()
    }
}

class IndexWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (!AppPrefs(ctx).signedIn || AppPrefs(ctx).indexStopped) return Result.success()
        // The notification appears only once there is real work, and changes at most every 10 seconds:
        // a run with nothing to do never flashes it, and a busy one does not flicker.
        val watcher = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch(com.opensolr.mail.ui.Guard) {
            var shown = false
            var last = 0L
            var busySince = 0L
            MailIndexer.status.collect { st ->
                if (!worthShowing(st)) return@collect
                val now = System.currentTimeMillis()
                if (busySince == 0L) busySince = now
                // A few new messages are done in seconds and never show; only a long job gets the notification.
                if (!shown && now - busySince < 15_000L) return@collect
                if (shown && now - last < 10_000L) return@collect
                shown = true
                last = now
                goForeground(st)
            }
        }
        // Check again even when the status stops changing, so a long quiet stretch still shows.
        // and every 20 seconds after that, so it says so when nothing has moved for a while.
        val ticker = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch(com.opensolr.mail.ui.Guard) {
            kotlinx.coroutines.delay(16_000L)
            while (true) {
                val st = MailIndexer.status.value
                if (worthShowing(st)) goForeground(st)
                kotlinx.coroutines.delay(20_000L)
            }
        }
        return try {
            // Without the foreground notification Android stops a job after 10 minutes, so a run ends by
            // itself before that and the next one carries on; one that got the notification goes on for 30.
            val outcome = MailIndexer(ctx).run(deadline = System.currentTimeMillis() + BACKGROUND_RUN_MS)
            com.opensolr.mail.util.Diag.log("IndexWorker", "outcome " + outcome + " attempt " + runAttemptCount)
            when (outcome) {
                MailIndexer.Outcome.DONE -> Result.success()
                MailIndexer.Outcome.MORE -> { Work.index(ctx, continuation = true); Result.success() }
                // tried again with a growing pause, a few times, never for ever: the error stays in Settings, and the
                // next new mail or the next opening of the app starts it again
                MailIndexer.Outcome.RETRY -> if (runAttemptCount + 1 >= MAX_RETRIES) Result.failure() else Result.retry()
            }
        } catch (e: Exception) {
            com.opensolr.mail.util.Diag.log("IndexWorker", "doWork threw", e)
            throw e
        } finally {
            watcher.cancel()
            ticker.cancel()
        }
    }

    private val startedAt = System.currentTimeMillis()

    /** Android refuses the notification while the app is in the background; the run then stays within the background limit. */
    /** The notification only when it tells something: a stage at work with messages or attachments actually left. */
    private fun worthShowing(st: MailIndexer.Status) =
        st.phase != MailIndexer.Phase.IDLE && (st.messagesLeft > 0 || st.attLeft > 0)

    private suspend fun goForeground(st: MailIndexer.Status) {
        if (!worthShowing(st)) return
        // The refusal happens later, inside WorkManager's service, so success is judged by whether the app is on screen.
        val visible = android.app.ActivityManager.RunningAppProcessInfo().also { android.app.ActivityManager.getMyMemoryState(it) }
            .importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        if (runCatching { setForeground(foreground(st)) }.isSuccess && visible) MailIndexer.extendRun(startedAt + FOREGROUND_RUN_MS)
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foreground(MailIndexer.status.value)

    private fun foreground(s: MailIndexer.Status): ForegroundInfo {
        Notifier.ensureChannels(applicationContext)
        val words = AppLanguage.wrap(applicationContext)
        fun n(v: Long) = String.format(java.util.Locale.US, "%,d", v)
        val title = words.getString(when (s.phase) {
            MailIndexer.Phase.MAIL -> R.string.idx_phase_mail
            MailIndexer.Phase.HISTORY -> R.string.idx_phase_history
            MailIndexer.Phase.ATTACHMENTS -> R.string.idx_phase_attachments
            MailIndexer.Phase.IDLE -> R.string.indexing
        })
        // Everything still left at Fastmail; the bar is the one of the stage at work, attachments or messages.
        // Only the counts that are not zero.
        val text = when {
            s.messagesLeft > 0 && s.attLeft > 0 -> words.getString(R.string.notif_left, n(s.messagesLeft), n(s.attLeft))
            s.messagesLeft > 0 -> words.getString(R.string.notif_mail_left, n(s.messagesLeft))
            s.attLeft > 0 -> words.getString(R.string.notif_att_left, n(s.attLeft))
            else -> null
        }
        val progress = if (s.phase == MailIndexer.Phase.ATTACHMENTS) s.attachmentProgress else s.messageProgress
        val n = NotificationCompat.Builder(applicationContext, Notifier.CHANNEL_APP)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .apply { if (text != null) setContentText(text) }
            .setStyle(NotificationCompat.BigTextStyle().bigText(listOfNotNull(
                text,
                // what this run did so far: mail the index already held is left as it is, the rest is written
                words.getString(R.string.notif_run, n(s.ranSkipped), n(s.ranWritten)),
                (System.currentTimeMillis() - s.movedAt).takeIf { s.movedAt > 0 && it >= 90_000L }?.let { words.getString(R.string.notif_quiet, (it / 60_000L).coerceAtLeast(1).toString()) },
            ).joinToString("\n")))
            .apply { if (progress != null) setProgress(1000, (progress.first * 1000 / progress.second).toInt(), false) }
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ForegroundInfo(42, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(42, n)
    }

    private companion object {
        const val MAX_RETRIES = 6
        const val BACKGROUND_RUN_MS = 8 * 60_000L
        const val FOREGROUND_RUN_MS = 30 * 60_000L
    }
}
