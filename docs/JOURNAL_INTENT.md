# Journal and hydration entries by broadcast (fork-only, Android)

This fork lets another app on the phone write NOOP journal answers through a signed Android
broadcast. It exists so Home Assistant (through its companion app's `command_broadcast_intent`)
can log or clear journal answers and add water to the Hydration tracker, while NOOP stays the single
source of truth. Every accepted
change is pushed back to the self-hosted receiver about ten seconds later, so the receiver's copy
follows NOOP.

Upstream NOOP has no inbound path at all; this adds exactly one, limited to the `journal` table.

## Requirements

- Self-hosted push configured (Settings → Advanced → Self-hosted push) with a bearer token. The
  signing key is derived from that token, so nothing else has to be entered in NOOP.
- The question must already exist in NOOP (a starter question, an imported WHOOP question, or a
  custom one added in Insights). Unknown questions are refused, so a typo in an automation cannot
  create a new behaviour.

## Broadcast

| Field | Value |
|---|---|
| Package | the app id, e.g. `com.noop.whoop.staging` for fork release builds |
| Class | `com.noop.journal.JournalIntentReceiver` |
| Action | `com.noop.action.JOURNAL_ENTRY` |
| Extra `payload` | compact JSON (below), as a String |
| Extra `sig` | lowercase hex HMAC-SHA256 of the payload's UTF-8 bytes, as a String |

Signing key: `HMAC-SHA256(key = UTF-8(push bearer token), message = "noop-journal-intent/v1")`.

Payload:

```json
{"v":1,"op":"set","day":"2026-12-15","question":"Did you use a sauna?","yes":true,"value":null,"notes":"20 min","ts":1765800000000}
{"v":1,"op":"delete","day":"2026-12-15","question":"Did you use a sauna?","ts":1765800000000}
```

Water on the Hydration tracker (needs **Settings → Hydration tracking** on in NOOP):

```json
{"v":1,"op":"water","day":"2026-12-15","ml":237,"id":"6f1c2a9e-4b7d-4c1e-9a3f-2d8e5b0c7a11","ts":1765800000000}
```

- `ml` is a whole number of millilitres, positive to add and negative to remove (at most 5000 either
  way). It is applied to the hand-logged hydration total exactly like a tap on NOOP's Hydration screen.
- `id` (8-64 letters, digits or dashes) must be unique per entry. Hydration is additive, so entries are
  de-duplicated by `id` instead of ordered by `ts`: a repeated entry counts once, and two entries
  delivered out of order both count.

- `day` is the journal day (`YYYY-MM-DD`), the same day Insights shows the answer under.
- `yes` is required for `set`. `value` is only for numeric items and implies `yes: true`.
- `notes` absent leaves an existing note alone; `null` or blank clears it.
- `ts` is the sender's clock in milliseconds. Payloads older than 24 hours or more than 10 minutes
  in the future are refused, and for each (day, question) only a newer `ts` than the last applied
  one is accepted, so replays and out-of-order delivery cannot roll an answer back.
- Unknown members are refused.

Home Assistant example (the `noop_push` integration builds this for you through its
`noop_push.log_journal` action):

```yaml
action: notify.mobile_app_your_phone
data:
  message: command_broadcast_intent
  data:
    intent_package_name: com.noop.whoop.staging
    intent_class_name: com.noop.journal.JournalIntentReceiver
    intent_action: com.noop.action.JOURNAL_ENTRY
    intent_extras: "payload:<url-encoded JSON>:urlencoded,sig:<hex>:String"
```

## What NOOP records

Only the outcome code and counters, in the `journal_intent_status` preferences, and one log line
with the outcome code. Payload content never reaches the log. Codes: `ACCEPTED`, `MISSING_EXTRAS`,
`NOT_CONFIGURED`, `BAD_SIGNATURE`, `MALFORMED`, `STALE`, `FUTURE`, `REPLAYED`, `UNKNOWN_QUESTION`,
`VALUE_FOR_YES_NO_ITEM`, `STORAGE_FAILED`.

## Files

- `android/app/src/main/java/com/noop/journal/JournalIntentProtocol.kt`: parsing, signing, freshness.
- `android/app/src/main/java/com/noop/journal/JournalIntentReceiver.kt`: the receiver and storage.
- `android/app/src/main/java/com/noop/journal/JournalPushTrigger.kt`: pushes journal edits promptly.
- `android/app/src/test/java/com/noop/journal/JournalIntentProtocolTest.kt`: unit tests, including a
  signature vector shared with the Home Assistant integration.
