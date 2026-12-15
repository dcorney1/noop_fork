package com.noop.journal

import android.content.Context
import androidx.room.InvalidationTracker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.noop.data.WhoopDatabase
import com.noop.push.SelfHostedPushScheduler
import com.noop.push.SelfHostedPushSettings
import java.util.concurrent.TimeUnit

/**
 * Fork-only: push journal changes soon after they happen instead of waiting for the next strap
 * offload, so a receiver such as Home Assistant mirrors an answer within about a minute.
 *
 * One Room observer on the `journal` table covers every writer (Insights taps, imports and
 * [JournalIntentReceiver]). Bursts collapse into one unique, delayed WorkManager request, which then
 * asks the existing self-hosted push scheduler for a normal catch-up run. Nothing is queued while
 * self-hosted push is unconfigured, and the push itself keeps its own network policy.
 */
object JournalPushTrigger {
    private const val UNIQUE_WORK = "journal-push-debounce"
    private const val DEBOUNCE_SECONDS = 10L

    @Volatile private var installed = false

    /** Register the table observer once per process. Cheap: Room does not open the database here. */
    fun install(context: Context) {
        if (installed) return
        synchronized(this) {
            if (installed) return
            installed = true
        }
        val app = context.applicationContext
        runCatching {
            WhoopDatabase.get(app).invalidationTracker.addObserver(
                object : InvalidationTracker.Observer("journal") {
                    override fun onInvalidated(tables: Set<String>) = schedule(app)
                },
            )
        }
    }

    /** Queue (or push back) the debounced catch-up. A no-op unless push is enabled and configured. */
    fun schedule(context: Context) {
        val app = context.applicationContext
        if (SelfHostedPushSettings.from(app).enabledEndpoint() == null) return
        runCatching {
            val request = OneTimeWorkRequest.Builder(JournalPushDebounceWorker::class.java)
                .setInitialDelay(DEBOUNCE_SECONDS, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(app).enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.REPLACE, request)
        }
    }
}

/** Runs once the journal has been quiet for the debounce period and hands off to the push scheduler. */
class JournalPushDebounceWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        SelfHostedPushScheduler.enqueueManualCatchUp(applicationContext)
        return Result.success()
    }
}
