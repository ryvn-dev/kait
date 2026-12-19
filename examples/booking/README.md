# Booking recipe

A copy-and-modify booking agent: a read tool searches hotels, a
write tool creates the booking only when the typed caller context
carries the user's confirmation, and the declared idempotency key
(the request id) makes a repeated confirmation create one booking.
The run sits inside `withBudget` and returns a typed
`BookingConfirmation` via `invokeStructured`.

The tool definitions match the booking example in the top-level
README. Providers are in-memory mocks (`Hotels`, `Bookings`), so
the recipe runs and tests offline with `FakeModel`; swap them for
real services without changing the agent shape.

Run it (scripted `FakeModel` unless `OPENAI_API_KEY` is set):

```bash
./gradlew :examples:booking:run
./gradlew :examples:booking:test
```

Tests cover the happy path, a denied unconfirmed write executing
zero times, a repeated confirmation not double-booking, and the
budget ceiling stopping the run.

Decision notes: prices and availability are live read-tool data,
not prompt or RAG content; confirmation lives in typed context,
not in the system prompt; the booking service owns idempotent
creation by key, Kait only carries the key to it.
