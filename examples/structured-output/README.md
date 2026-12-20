# Structured output example

Classify support emails into a typed `Ticket` instead of parsing
model text yourself. `Ticket` is a `@Serializable` data class
(`category`, `priority`, `summary`), and one call does the work:

<!-- illustrative: excerpt from StructuredOutput.kt -->
```kotlin
val ticket = agent.invoke<Ticket>(email) { ticket ->
    if (ticket.priority in 1..3) null else "priority must be 1, 2 or 3"
}
```

The trailing lambda is domain validation: return `null` to accept
the value, or a reason to reject it. A reply that is not valid
JSON for `Ticket`, or that fails validation, gets one repair turn
inside the same call, with the problem sent back to the model. If
the reply is still invalid, the call throws
`StructuredOutputException` rather than returning a half-parsed
ticket, and truncated output is never returned as a ticket. The
example catches that exception and maps the two outcomes onto a
sealed `Triage` type: `Classified(ticket)` or
`NeedsHuman(reason)`, so the failure path is a value your code
handles, not a string it re-parses.

## Run

```bash
./gradlew :examples:structured-output:run
./gradlew :examples:structured-output:test
```

Without `OPENAI_API_KEY` a scripted `FakeModel` drives the demo:
the first email classifies cleanly and prints
`Ticket: Ticket(category=BILLING, priority=1, summary=Charged twice this month)`,
and the second gets a non-JSON answer, a repair turn that is
still not JSON, and prints `Needs a human: ...`. With a key set,
both emails go to OpenAI (default model `gpt-6-luna`,
`OPENAI_MODEL` to override) and the same code classifies whatever
the model returns, or routes it to a human.

Tests cover valid JSON becoming a typed ticket (with a response
schema on the request), one invalid reply being repaired inside
the same call, output that stays invalid surfacing as
`StructuredOutputException`, domain validation failures using the
same repair turn, and truncated output never becoming a ticket.
