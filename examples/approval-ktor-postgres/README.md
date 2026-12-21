# Approval over Ktor, on a JDBC store

A small Ktor service whose agent pauses for a person before it books
a room, and resumes after a restart.

- One read tool (`search_rooms`) runs at once; one write tool
  (`book_room`) is declared with `requireApproval` and never runs
  before it is approved.
- The experimental `kaitTurns` routes start, list, decide and resume
  the turn; the owner and the decider come from the principal only.
- Turns live in the experimental `JdbcExecutionStore`: SQLite by
  default, PostgreSQL with a `jdbc:postgresql:` URL. Stop the service
  between pause and resume and the turn is still there.
- The booking is keyed by its idempotency key, so it is made once.
- A scripted `FakeModel` plays the model, so it runs offline.

## Run it

```bash
./gradlew :examples:approval-ktor-postgres:run     # SQLite file build/approval-ktor.db
KAIT_EXAMPLE_DB_URL='jdbc:postgresql://localhost:5432/kait?user=<user>&password=<password>' \
  ./gradlew :examples:approval-ktor-postgres:run   # PostgreSQL instead
./gradlew :examples:approval-ktor-postgres:test
```

It listens on port 8080 (`PORT` to change it). Delete
`examples/approval-ktor-postgres/build/approval-ktor.db` to reset; a
run id is used once.

## Start, approve, resume

Start the turn. The agent searches, then asks to book; the answer
lists the approval it waits for, with the booking's arguments:

```bash
curl -s -X POST localhost:8080/turns/trip-1 \
  -H 'Content-Type: application/json' \
  -d '{"message":"Book a room in Lisbon for two nights."}'
# {"runId":"trip-1","status":"awaiting_approval","approvals":[{"approvalId":"<id>",
#   "toolCallId":"call_book","toolName":"book_room","arguments":{"hotelId":"hotel-1","nights":2},...}]}
```

Now stop the service (Ctrl-C) and start it again with the same
command: the paused turn is in the database, not in memory.
`curl -s localhost:8080/turns/trip-1/approvals` lists it again.

Approve it with the id from the first answer (or reject it with
`{"approvalId":"<id>","decision":"reject","message":"Too expensive"}`,
and the model reads why). Nothing runs yet:

```bash
curl -s -X POST localhost:8080/turns/trip-1/decisions \
  -H 'Content-Type: application/json' \
  -d '{"approvalId":"<id>","decision":"approve"}'
# {"runId":"trip-1","approvals":[]}
```

Resume it. The booking runs once and the turn completes; a second
resume answers 409 `run_finished` and books nothing:

```bash
curl -s -X POST localhost:8080/turns/trip-1/resume
# {"runId":"trip-1","status":"completed","text":"Booking result: booked hotel-1 for 2 nights (booking ...)",...}
```

`/turns/trip-1/stream` and `/turns/trip-1/resume/stream` are the SSE
forms.

## Tests

`ApprovalServiceTest` runs offline over a temporary SQLite file: the
pause, a restart (a new store, agent and application over the same
file), approve and resume with one booking; a rejection that books
nothing and reaches the model; a resume before the decision.
`PostgresApprovalServiceTest` runs the restart scenario against the
database named by `KAIT_TEST_POSTGRES_URL`; without that variable the
build leaves it out, so it is neither run nor reported as skipped.

## What it does not do

- **No authentication of its own.** Every request runs as the fixed
  demo principal `demo-user` (`principalId = { DEMO_PRINCIPAL }`).
  That is for the demo only: anyone who can reach the port is that
  user. A real service resolves the principal from its own
  authentication inside `authenticate { }`; that principal becomes
  the turn's owner and the decider, and another principal's turn
  answers 404.
- The owner decides their own booking (the approver rule is
  `by == approval.binding.principal`). A route for a separate
  approver, such as a manager, is not part of `kaitTurns`.
- No real model and no real booking system: the model is scripted,
  and bookings are rows in a `demo_bookings` table.
- `kaitTurns`, the turn API and `kait-store-jdbc` are experimental;
  `kait-store-jdbc` is not published yet.
