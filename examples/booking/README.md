# Booking recipe

A copy-and-modify booking agent: a read tool searches hotels, a
write tool creates the booking only when the typed caller context
carries the offer the user confirmed (hotel and total) and the
model's arguments match it. The idempotency key is the intent id
the application minted for that confirmation, so a repeated
request, or a model that calls the tool twice, creates one booking.
The run sits inside `withBudget` and returns a typed
`BookingConfirmation` via `invokeStructured`.

Providers are in-memory mocks (`Hotels`, `Bookings`), so
the recipe runs and tests offline with `FakeModel`; swap them for
real services without changing the agent shape.

Run it (scripted `FakeModel` unless `OPENAI_API_KEY` is set):

```bash
./gradlew :examples:booking:run
./gradlew :examples:booking:test
```

Tests cover the happy path, a denied unconfirmed write executing
zero times, a write that differs from the confirmed offer being
denied, the model calling the write twice in one run, a repeated
request not double-booking, and the budget ceiling stopping the
run.

`verifyWrites` cannot search this recipe: its agent has no execution
store, and a repeated request is safe because the booking service knows
the key. `examples/approval-ktor-postgres` has a store and such a test.

Decision notes: prices and availability are live read-tool data,
not prompt or RAG content; confirmation lives in typed context,
not in the system prompt; the intent id comes from application
code, never from the model, because a model that retries can
write a new id; the booking service owns idempotent creation by
key, Kait only carries the key to it.
