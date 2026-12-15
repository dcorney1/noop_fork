package com.noop.journal

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.LocalDate
import java.time.format.DateTimeParseException
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Fork-only: the wire contract for journal entries that arrive by Android broadcast (for example
 * from the Home Assistant companion app's `command_broadcast_intent`). Pure JVM code, no Android
 * types, so every rule here is unit-tested on the plain JVM.
 *
 * The broadcast carries two string extras:
 *  - [EXTRA_PAYLOAD]: a compact JSON object (see [parse]);
 *  - [EXTRA_SIG]: lowercase hex HMAC-SHA256 of the payload's UTF-8 bytes, keyed with [deriveKey].
 *
 * The key is derived from the self-hosted push bearer token, which the receiver that issued it
 * already holds, so no second secret has to be typed into either app. Deriving it (rather than
 * using the token itself) means a captured broadcast never exposes the push credential.
 *
 * Freshness and ordering: every payload carries the sender's clock in milliseconds. A payload more
 * than [MAX_AGE_MS] old or [MAX_FUTURE_SKEW_MS] in the future is refused, and the receiver applies
 * a payload for a (day, question) only if its timestamp is newer than the last one it applied for
 * that pair, so a replayed or reordered broadcast can never roll an answer back.
 */
object JournalIntentProtocol {
    const val ACTION = "com.noop.action.JOURNAL_ENTRY"
    const val EXTRA_PAYLOAD = "payload"
    const val EXTRA_SIG = "sig"
    const val VERSION = 1
    const val MAX_PAYLOAD_CHARS = 4_096
    const val MAX_QUESTION_CHARS = 300
    const val MAX_NOTES_CHARS = 1_000
    const val MAX_WATER_ML = 5_000
    const val MAX_AGE_MS = 24L * 60 * 60 * 1000
    const val MAX_FUTURE_SKEW_MS = 10L * 60 * 1000
    private const val KEY_LABEL = "noop-journal-intent/v1"

    /** What a valid payload asks for. [notesPresent] distinguishes "leave notes alone" from "clear". */
    sealed interface Command {
        val day: String
        val tsMillis: Long

        /** A journal answer: carries the question it is for. */
        sealed interface Journal : Command {
            val question: String
        }

        data class Set(
            override val day: String,
            override val question: String,
            override val tsMillis: Long,
            val answeredYes: Boolean,
            val numericValue: Double?,
            val notesPresent: Boolean,
            val notes: String?,
        ) : Journal

        data class Delete(
            override val day: String,
            override val question: String,
            override val tsMillis: Long,
        ) : Journal

        /**
         * Add ([ml] > 0) or remove ([ml] < 0) water on the Hydration tracker for [day]. Hydration is
         * additive, so each entry carries a unique [entryId] and is applied at most once.
         */
        data class Water(
            override val day: String,
            override val tsMillis: Long,
            val ml: Int,
            val entryId: String,
        ) : Command
    }

    /** Stable reason codes; the receiver persists only these, never payload content. */
    enum class Rejection {
        MISSING_EXTRAS, NOT_CONFIGURED, BAD_SIGNATURE, MALFORMED, STALE, FUTURE, REPLAYED,
        UNKNOWN_QUESTION, VALUE_FOR_YES_NO_ITEM, STORAGE_FAILED,
    }

    class InvalidPayload(message: String) : IllegalArgumentException(message)

    /** HMAC-SHA256(token, [KEY_LABEL]): the signing key both ends compute from the push token. */
    fun deriveKey(pushToken: String): ByteArray =
        hmac(pushToken.toByteArray(StandardCharsets.UTF_8), KEY_LABEL.toByteArray(StandardCharsets.UTF_8))

    /** Lowercase hex HMAC-SHA256 of [payload] under [key]. */
    fun sign(key: ByteArray, payload: String): String =
        hmac(key, payload.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** Constant-time comparison of [signature] against the expected signature for [payload]. */
    fun verify(key: ByteArray, payload: String, signature: String): Boolean {
        val normalized = signature.trim().lowercase()
        if (!normalized.matches(HEX_64)) return false
        val expected = sign(key, payload).toByteArray(StandardCharsets.US_ASCII)
        return MessageDigest.isEqual(expected, normalized.toByteArray(StandardCharsets.US_ASCII))
    }

    /**
     * Strictly parse a payload. Accepted shape (member order irrelevant, unknown members refused so a
     * typo cannot silently change meaning):
     *
     * `{"v":1,"op":"set","day":"2026-12-15","question":"Did you use a sauna?","yes":true,
     *   "value":null,"notes":"...","ts":1765800000000}`
     *
     * `op` is `set` or `delete`. For `set`, `yes` is required; `value` (finite number) and `notes`
     * are optional, and an absent `notes` leaves any existing note untouched. `delete` takes only
     * `v`, `op`, `day`, `question` and `ts`.
     *
     * `op` `water` adds to (or, with a negative `ml`, removes from) the Hydration tracker:
     * `{"v":1,"op":"water","day":"2026-12-15","ml":237,"id":"<unique entry id>","ts":1765800000000}`.
     */
    fun parse(payload: String): Command {
        if (payload.length > MAX_PAYLOAD_CHARS) throw InvalidPayload("payload too long")
        val obj = try {
            JSONObject(payload)
        } catch (_: Throwable) {
            throw InvalidPayload("payload is not a JSON object")
        }
        val members = obj.keys().asSequence().toSet()
        val version = obj.opt("v")
        if (version !is Number || version.toDouble() != VERSION.toDouble()) throw InvalidPayload("unsupported version")
        val op = obj.opt("op") as? String ?: throw InvalidPayload("op must be a string")
        val allowed = when (op) {
            "set" -> setOf("v", "op", "day", "question", "yes", "value", "notes", "ts")
            "delete" -> setOf("v", "op", "day", "question", "ts")
            "water" -> setOf("v", "op", "day", "ml", "id", "ts")
            else -> throw InvalidPayload("unknown op")
        }
        if (!allowed.containsAll(members)) throw InvalidPayload("unexpected member")

        val day = obj.opt("day") as? String ?: throw InvalidPayload("day must be a string")
        if (!day.matches(DAY)) throw InvalidPayload("day must be YYYY-MM-DD")
        try {
            LocalDate.parse(day)
        } catch (_: DateTimeParseException) {
            throw InvalidPayload("day is not a calendar date")
        }
        val ts = wholeNumber(obj.opt("ts")) ?: throw InvalidPayload("ts must be an integer (ms)")
        if (ts <= 0) throw InvalidPayload("ts must be positive")

        if (op == "water") {
            val ml = wholeNumber(obj.opt("ml")) ?: throw InvalidPayload("ml must be an integer")
            if (ml == 0L || ml !in -MAX_WATER_ML..MAX_WATER_ML) throw InvalidPayload("ml out of range")
            val id = obj.opt("id") as? String ?: throw InvalidPayload("id must be a string")
            if (!id.matches(ENTRY_ID)) throw InvalidPayload("id must be 8-64 letters, digits or dashes")
            return Command.Water(day, ts, ml.toInt(), id)
        }

        val question = (obj.opt("question") as? String)?.trim()
            ?: throw InvalidPayload("question must be a string")
        if (question.isEmpty() || question.length > MAX_QUESTION_CHARS) throw InvalidPayload("question length")

        if (op == "delete") return Command.Delete(day, question, ts)

        val yes = obj.opt("yes") as? Boolean ?: throw InvalidPayload("yes must be a boolean")
        val value = when (val raw = obj.opt("value")) {
            null, JSONObject.NULL -> null
            is Number -> raw.toDouble().also { if (!it.isFinite()) throw InvalidPayload("value must be finite") }
            else -> throw InvalidPayload("value must be a number or null")
        }
        val notesPresent = "notes" in members
        val notes = when (val raw = obj.opt("notes")) {
            null, JSONObject.NULL -> null
            is String -> raw.takeIf { it.isNotBlank() }?.also {
                if (it.length > MAX_NOTES_CHARS) throw InvalidPayload("notes too long")
            }
            else -> throw InvalidPayload("notes must be a string or null")
        }
        if (value != null && !yes) throw InvalidPayload("a numeric value implies yes")
        return Command.Set(day, question, ts, yes, value, notesPresent, notes)
    }

    /** Null when fresh; otherwise the reason the timestamp is refused. */
    fun freshness(tsMillis: Long, nowMillis: Long): Rejection? = when {
        tsMillis > nowMillis + MAX_FUTURE_SKEW_MS -> Rejection.FUTURE
        tsMillis < nowMillis - MAX_AGE_MS -> Rejection.STALE
        else -> null
    }

    /**
     * Map [incoming] onto an existing question so a small spelling or case difference from Home
     * Assistant never creates a second behaviour. [norm] must be the app's own question normaliser
     * (`normJournalKey`); candidates are tried in order and the first match's verbatim text wins.
     */
    fun resolveQuestion(incoming: String, candidates: List<String>, norm: (String) -> String): String? {
        val key = norm(incoming)
        return candidates.firstOrNull { norm(it) == key }?.trim()
    }

    /** The replay-guard key for one (day, question) pair, using the same normaliser. */
    fun guardKey(day: String, question: String, norm: (String) -> String): String = "$day|${norm(question)}"

    private fun wholeNumber(raw: Any?): Long? {
        val number = raw as? Number ?: return null
        val long = number.toLong()
        return if (number.toDouble() == long.toDouble()) long else null
    }

    private fun hmac(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    private val HEX_64 = Regex("[0-9a-f]{64}")
    private val DAY = Regex("\\d{4}-\\d{2}-\\d{2}")
    private val ENTRY_ID = Regex("[A-Za-z0-9-]{8,64}")
}
