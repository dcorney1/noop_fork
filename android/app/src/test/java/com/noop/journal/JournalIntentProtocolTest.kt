package com.noop.journal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class JournalIntentProtocolTest {
    private val token = "test-token-0123456789abcdef"
    private val payload =
        """{"v":1,"op":"set","day":"2026-12-15","question":"Did you use a sauna?","yes":true,"ts":1765800000000}"""

    /** Shared vector: the Home Assistant integration's tests assert the same three values. */
    @Test fun keyAndSignatureMatchTheCrossLanguageVector() {
        val key = JournalIntentProtocol.deriveKey(token)
        assertEquals(
            "a4de55dd2d64fb668717d6ebc499164a492c5f8496bd6b2e602e828b621c0363",
            key.joinToString("") { "%02x".format(it.toInt() and 0xff) },
        )
        assertEquals(
            "527d497d873f5900ce4833778679f48587d851313b59fc0224385c58d6369eaa",
            JournalIntentProtocol.sign(key, payload),
        )
    }

    @Test fun verifyAcceptsOnlyTheExactPayloadAndKey() {
        val key = JournalIntentProtocol.deriveKey(token)
        val sig = JournalIntentProtocol.sign(key, payload)
        assertTrue(JournalIntentProtocol.verify(key, payload, sig))
        assertTrue(JournalIntentProtocol.verify(key, payload, sig.uppercase()))
        assertFalse(JournalIntentProtocol.verify(key, payload.replace("true", "false"), sig))
        assertFalse(JournalIntentProtocol.verify(JournalIntentProtocol.deriveKey("other"), payload, sig))
        assertFalse(JournalIntentProtocol.verify(key, payload, "not-hex"))
        assertFalse(JournalIntentProtocol.verify(key, payload, sig.dropLast(2)))
    }

    @Test fun parsesSetWithAndWithoutNotes() {
        val plain = JournalIntentProtocol.parse(payload) as JournalIntentProtocol.Command.Set
        assertEquals("2026-12-15", plain.day)
        assertEquals("Did you use a sauna?", plain.question)
        assertTrue(plain.answeredYes)
        assertNull(plain.numericValue)
        assertFalse(plain.notesPresent)

        val numeric = JournalIntentProtocol.parse(
            """{"v":1,"op":"set","day":"2026-12-15","question":" Caffeine ","yes":true,"value":150.5,"notes":"","ts":5}""",
        ) as JournalIntentProtocol.Command.Set
        assertEquals("Caffeine", numeric.question)
        assertEquals(150.5, numeric.numericValue!!, 0.0)
        assertTrue(numeric.notesPresent)
        assertNull(numeric.notes) // blank notes clear the note
    }

    @Test fun parsesDelete() {
        val command = JournalIntentProtocol.parse(
            """{"v":1,"op":"delete","day":"2026-02-28","question":"Q","ts":10}""",
        )
        assertTrue(command is JournalIntentProtocol.Command.Delete)
        assertEquals(10L, command.tsMillis)
    }

    @Test fun parsesWaterEntries() {
        val add = JournalIntentProtocol.parse(
            """{"v":1,"op":"water","day":"2026-12-15","ml":237,"id":"6f1c2a9e-4b7d-4c1e-9a3f-2d8e5b0c7a11","ts":5}""",
        ) as JournalIntentProtocol.Command.Water
        assertEquals(237, add.ml)
        assertEquals("6f1c2a9e-4b7d-4c1e-9a3f-2d8e5b0c7a11", add.entryId)
        val remove = JournalIntentProtocol.parse(
            """{"v":1,"op":"water","day":"2026-12-15","ml":-237,"id":"abcdefgh","ts":6}""",
        ) as JournalIntentProtocol.Command.Water
        assertEquals(-237, remove.ml)
        val bad = listOf(
            """{"v":1,"op":"water","day":"2026-12-15","ml":0,"id":"abcdefgh","ts":1}""",
            """{"v":1,"op":"water","day":"2026-12-15","ml":5001,"id":"abcdefgh","ts":1}""",
            """{"v":1,"op":"water","day":"2026-12-15","ml":23.5,"id":"abcdefgh","ts":1}""",
            """{"v":1,"op":"water","day":"2026-12-15","ml":237,"id":"short","ts":1}""",
            """{"v":1,"op":"water","day":"2026-12-15","ml":237,"id":"bad id with spaces","ts":1}""",
            """{"v":1,"op":"water","day":"2026-12-15","ml":237,"ts":1}""",
            """{"v":1,"op":"water","day":"2026-12-15","ml":237,"id":"abcdefgh","question":"Q","ts":1}""",
        )
        for (raw in bad) {
            try {
                JournalIntentProtocol.parse(raw)
                fail("accepted: $raw")
            } catch (_: JournalIntentProtocol.InvalidPayload) {
            }
        }
    }

    @Test fun refusesMalformedPayloads() {
        val bad = listOf(
            "not json",
            """{"v":2,"op":"set","day":"2026-12-15","question":"Q","yes":true,"ts":1}""",
            """{"v":1,"op":"upsert","day":"2026-12-15","question":"Q","yes":true,"ts":1}""",
            """{"v":1,"op":"set","day":"2026-02-30","question":"Q","yes":true,"ts":1}""",
            """{"v":1,"op":"set","day":"15/12/2026","question":"Q","yes":true,"ts":1}""",
            """{"v":1,"op":"set","day":"2026-12-15","question":"  ","yes":true,"ts":1}""",
            """{"v":1,"op":"set","day":"2026-12-15","question":"Q","yes":"true","ts":1}""",
            """{"v":1,"op":"set","day":"2026-12-15","question":"Q","ts":1}""",
            """{"v":1,"op":"set","day":"2026-12-15","question":"Q","yes":true,"ts":1.5}""",
            """{"v":1,"op":"set","day":"2026-12-15","question":"Q","yes":true,"ts":0}""",
            """{"v":1,"op":"set","day":"2026-12-15","question":"Q","yes":false,"value":3,"ts":1}""",
            """{"v":1,"op":"set","day":"2026-12-15","question":"Q","yes":true,"value":"3","ts":1}""",
            """{"v":1,"op":"set","day":"2026-12-15","question":"Q","yes":true,"ts":1,"extra":1}""",
            """{"v":1,"op":"delete","day":"2026-12-15","question":"Q","yes":true,"ts":1}""",
        )
        for (raw in bad) {
            try {
                JournalIntentProtocol.parse(raw)
                fail("accepted: $raw")
            } catch (_: JournalIntentProtocol.InvalidPayload) {
            }
        }
    }

    @Test fun freshnessWindow() {
        val now = 1_765_800_000_000L
        assertNull(JournalIntentProtocol.freshness(now, now))
        assertNull(JournalIntentProtocol.freshness(now - JournalIntentProtocol.MAX_AGE_MS, now))
        assertEquals(
            JournalIntentProtocol.Rejection.STALE,
            JournalIntentProtocol.freshness(now - JournalIntentProtocol.MAX_AGE_MS - 1, now),
        )
        assertEquals(
            JournalIntentProtocol.Rejection.FUTURE,
            JournalIntentProtocol.freshness(now + JournalIntentProtocol.MAX_FUTURE_SKEW_MS + 1, now),
        )
    }

    @Test fun resolvesQuestionsThroughTheNormaliser() {
        val norm: (String) -> String = { it.trim().lowercase().replace(Regex("\\s+"), " ") }
        val known = listOf("Did you use a sauna?", "Did you take magnesium?")
        assertEquals("Did you use a sauna?", JournalIntentProtocol.resolveQuestion("did  you use a SAUNA? ", known, norm))
        assertNull(JournalIntentProtocol.resolveQuestion("Did you use a sauna", known, norm))
        assertEquals(
            "2026-12-15|did you use a sauna?",
            JournalIntentProtocol.guardKey("2026-12-15", "Did you use a sauna?", norm),
        )
    }
}
