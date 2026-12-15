package com.noop.journal

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.noop.NoopApplication
import com.noop.analytics.HydrationStore
import com.noop.data.JournalEntry
import com.noop.push.SelfHostedPushSettings
import com.noop.ui.JOURNAL_DEVICE_ID
import com.noop.ui.loadJournalCatalogItems
import com.noop.ui.normJournalKey
import com.noop.ui.resolveJournalItems
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * Fork-only: accepts signed journal entries by broadcast (see [JournalIntentProtocol]). Built for the
 * Home Assistant companion app's `command_broadcast_intent`, but any sender that holds the push token
 * can use it. Exported because the sender is another app; the HMAC signature is what authorises it.
 *
 * Answers are written exactly like a tap in Insights: under the native `noop-journal` source and
 * the verbatim question text NOOP already knows. Unknown questions are refused, so a typo in an
 * automation cannot invent a new behaviour; add the question in NOOP first. Water entries are added
 * to (or removed from) the Hydration tracker exactly like a tap on its screen.
 */
class JournalIntentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != JournalIntentProtocol.ACTION) return
        val app = context.applicationContext
        val payload = intent.getStringExtra(JournalIntentProtocol.EXTRA_PAYLOAD)
        val signature = intent.getStringExtra(JournalIntentProtocol.EXTRA_SIG)
        val pending = goAsync()
        scope.launch {
            val outcome = try {
                JournalIntentHandler.handle(app, payload, signature, System.currentTimeMillis())
            } catch (_: Throwable) {
                JournalIntentProtocol.Rejection.STORAGE_FAILED
            }
            JournalIntentStatus.record(app, outcome)
            // Reason codes only: payloads and questions are health data and never reach the log.
            Log.i(TAG, if (outcome == null) "journal entry applied" else "journal entry refused: $outcome")
            pending.finish()
        }
    }

    private companion object {
        const val TAG = "NoopJournalIntent"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

/** Verification and storage, separated from the receiver so the order of checks is easy to audit. */
internal object JournalIntentHandler {
    /** Imported WHOOP journal rows live under the default strap id (see InsightsScreen). */
    private const val IMPORTED_JOURNAL_SOURCE = "my-whoop"

    /** Null when the entry was applied; otherwise why it was refused. */
    suspend fun handle(
        context: Context,
        payload: String?,
        signature: String?,
        nowMillis: Long,
    ): JournalIntentProtocol.Rejection? {
        if (payload.isNullOrEmpty() || signature.isNullOrEmpty()) return JournalIntentProtocol.Rejection.MISSING_EXTRAS
        val token = SelfHostedPushSettings.from(context).token() ?: return JournalIntentProtocol.Rejection.NOT_CONFIGURED
        if (!JournalIntentProtocol.verify(JournalIntentProtocol.deriveKey(token), payload, signature)) {
            return JournalIntentProtocol.Rejection.BAD_SIGNATURE
        }
        val command = try {
            JournalIntentProtocol.parse(payload)
        } catch (_: JournalIntentProtocol.InvalidPayload) {
            return JournalIntentProtocol.Rejection.MALFORMED
        }
        JournalIntentProtocol.freshness(command.tsMillis, nowMillis)?.let { return it }

        val repo = (context.applicationContext as NoopApplication).repository
        if (command is JournalIntentProtocol.Command.Water) return applyWater(context, repo, command, nowMillis)
        command as JournalIntentProtocol.Command.Journal
        val imported = repo.journal(IMPORTED_JOURNAL_SOURCE, ALL_FROM, ALL_TO).map { it.question }.distinct()
        val native = repo.journal(JOURNAL_DEVICE_ID, ALL_FROM, ALL_TO).map { it.question }.distinct()
        val items = resolveJournalItems(imported, loadJournalCatalogItems(context), includeHidden = true)
        val question = JournalIntentProtocol.resolveQuestion(
            command.question, items.map { it.canonical } + native, ::normJournalKey,
        ) ?: return JournalIntentProtocol.Rejection.UNKNOWN_QUESTION

        val guard = JournalIntentGuard(context)
        val guardKey = JournalIntentProtocol.guardKey(command.day, question, ::normJournalKey)
        if (!guard.isNewer(guardKey, command.tsMillis)) return JournalIntentProtocol.Rejection.REPLAYED

        when (command) {
            is JournalIntentProtocol.Command.Set -> {
                val item = items.firstOrNull { normJournalKey(it.canonical) == normJournalKey(question) }
                if (command.numericValue != null && item?.kind?.isNumeric != true) {
                    return JournalIntentProtocol.Rejection.VALUE_FOR_YES_NO_ITEM
                }
                val existing = repo.journal(JOURNAL_DEVICE_ID, command.day, command.day)
                    .firstOrNull { it.question == question }
                val notes = if (command.notesPresent) command.notes else existing?.notes
                repo.upsertJournal(
                    listOf(
                        JournalEntry(
                            deviceId = JOURNAL_DEVICE_ID,
                            day = command.day,
                            question = question,
                            answeredYes = command.answeredYes,
                            notes = notes,
                            numericValue = command.numericValue,
                        ),
                    ),
                )
            }
            is JournalIntentProtocol.Command.Delete ->
                repo.deleteJournalEntry(JOURNAL_DEVICE_ID, command.day, question)
        }
        guard.record(guardKey, command.tsMillis, nowMillis)
        // The table observer also fires; both land on the same debounced unique work.
        JournalPushTrigger.schedule(context)
        return null
    }

    /**
     * Add or remove water on the Hydration tracker, exactly as a tap on its screen does (the hand-logged
     * row, in ml). Entries are additive, so they are de-duplicated by entry id rather than ordered by
     * timestamp: two entries delivered out of order both count, a repeated one counts once.
     */
    private suspend fun applyWater(
        context: Context,
        repo: com.noop.data.WhoopRepository,
        command: JournalIntentProtocol.Command.Water,
        nowMillis: Long,
    ): JournalIntentProtocol.Rejection? {
        val seen = WaterEntryLedger(context)
        if (seen.contains(command.entryId)) return JournalIntentProtocol.Rejection.REPLAYED
        // HydrationStore files an entry under the local day containing a timestamp; midday of the
        // requested day lands on that day in any zone the phone may be in.
        val ts = LocalDate.parse(command.day).atTime(LocalTime.NOON).atZone(ZoneId.systemDefault()).toEpochSecond()
        if (command.ml > 0) HydrationStore.log(repo, command.ml, ts) else HydrationStore.remove(repo, -command.ml, ts)
        seen.record(command.entryId, nowMillis)
        return null
    }

    private const val ALL_FROM = "0000-01-01"
    private const val ALL_TO = "9999-12-31"
}

/** Per (day, question) newest-applied sender timestamp, so replays and reordering are harmless. */
internal class JournalIntentGuard(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isNewer(key: String, tsMillis: Long): Boolean = tsMillis > prefs.getLong(key, Long.MIN_VALUE)

    fun record(key: String, tsMillis: Long, nowMillis: Long) {
        val horizon = nowMillis - 2 * JournalIntentProtocol.MAX_AGE_MS
        val editor = prefs.edit()
        // Anything older than twice the freshness window can never be replayed past [freshness].
        prefs.all.forEach { (k, v) -> if (v is Long && v < horizon) editor.remove(k) }
        editor.putLong(key, tsMillis).commit()
    }

    private companion object {
        const val PREFS = "journal_intent_guard"
    }
}

/** Water entry ids already applied, kept for twice the freshness window (older ones are refused anyway). */
internal class WaterEntryLedger(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun contains(entryId: String): Boolean = prefs.contains(entryId)

    fun record(entryId: String, nowMillis: Long) {
        val horizon = nowMillis - 2 * JournalIntentProtocol.MAX_AGE_MS
        val editor = prefs.edit()
        prefs.all.forEach { (k, v) -> if (v is Long && v < horizon) editor.remove(k) }
        editor.putLong(entryId, nowMillis).commit()
    }

    private companion object {
        const val PREFS = "journal_intent_water_ids"
    }
}

/** Last outcome and counters, for troubleshooting without ever storing payload content. */
internal object JournalIntentStatus {
    private const val PREFS = "journal_intent_status"

    fun record(context: Context, outcome: JournalIntentProtocol.Rejection?) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val counter = if (outcome == null) "accepted" else "refused"
        prefs.edit()
            .putLong("last_at", System.currentTimeMillis())
            .putString("last_result", outcome?.name ?: "ACCEPTED")
            .putLong(counter, prefs.getLong(counter, 0L) + 1)
            .apply()
    }
}
