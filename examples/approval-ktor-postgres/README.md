# Approval over Ktor, on a JDBC store

A small Ktor service whose agent pauses before it books a room until
a second person approves, and resumes after a restart.

- One read tool (`search_rooms`) runs at once; one write tool
  (`book_room`) is declared with `requireApproval` and never runs
  before it is approved.
- Two demo principals: `requester` starts and resumes the turn,
  `approver` decides it. The approver rule accepts only `approver`,
  so the requester cannot approve their own booking.
- The experimental `kaitTurns` routes serve both: `/turns` for the
  owner, `/approvals/{approvalRef}` for the approver.
- Turns live in the experimental `JdbcExecutionStore` (SQLite, or
  PostgreSQL with a `jdbc:postgresql:` URL), so they survive a
  restart; the booking is keyed by its idempotency key and made once.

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

The requester starts the turn. The agent searches, then asks to book;
the answer lists the approval it waits for, with the booking's
arguments and the `approvalRef` the requester hands to the approver:

```bash
curl -s -X POST localhost:8080/turns/trip-1 -H 'X-Demo-User: requester' \
  -H 'Content-Type: application/json' \
  -d '{"message":"Book a room in Lisbon for two nights."}'
# {"runId":"trip-1","status":"awaiting_approval","approvals":[{"approvalId":"<id>",
#   "toolCallId":"call_book","toolName":"book_room","arguments":{"hotelId":"hotel-1","checkIn":"2027-03-14","nights":2},
#   "expiresAt":"...","approvalRef":"<ref>"}]}
```

Now stop the service (Ctrl-C) and start it again with the same
command: the paused turn is in the database, not in memory.

The approver lists it by the reference, sees the arguments, and
approves (or rejects with
`{"approvalId":"<id>","decision":"reject","message":"Too expensive"}`,
and the model reads why). Nothing runs yet:

```bash
curl -s localhost:8080/approvals/<ref> -H 'X-Demo-User: approver'
curl -s -X POST localhost:8080/approvals/<ref>/decisions -H 'X-Demo-User: approver' \
  -H 'Content-Type: application/json' \
  -d '{"approvalId":"<id>","decision":"approve"}'
# {"approvals":[]}
```

The same decision from the requester is refused: 403 on
`/turns/trip-1/decisions`, and 404 on `/approvals/<ref>/decisions`,
where a principal the rule refuses sees nothing.

The requester resumes. The booking runs once and the turn completes;
a second resume answers 409 `run_finished` and books nothing:

```bash
curl -s -X POST localhost:8080/turns/trip-1/resume -H 'X-Demo-User: requester'
# {"runId":"trip-1","status":"completed","text":"Booking result: booked hotel-1 for 2 nights (booking ...)",...}
```

`/turns/trip-1/stream` and `/turns/trip-1/resume/stream` are the SSE
forms.

## Tests

`ApprovalServiceTest` runs offline over a temporary SQLite file: the
requester's pause, a restart (a new store, agent and application over
the same file), the requester refused as a decider, the approver's
listing and approval, the requester's resume with one booking; a
rejection that books nothing and reaches the model; a resume before
the decision; a request with no demo principal.

One of its tests searches with `verifyWrites` (stops, lost and late
replies, expired approvals, repeated requests) for a history where one
request books two rooms. It calls the agent, not the routes, on an
in-memory store. To run it alone and read what it searched:

```bash
./gradlew :examples:approval-ktor-postgres:test --rerun --tests '*ApprovalServiceTest.no stop*'
```

`PostgresApprovalServiceTest` runs the restart scenario against the
database named by `KAIT_TEST_POSTGRES_URL`; without that variable the
build leaves it out, so it is neither run nor reported as skipped.

## What it does not do

- **No authentication of its own.** A request names its principal in
  the `X-Demo-User` header, `requester` or `approver`, and nothing
  checks it. That is for the demo only: anyone who can reach the port
  can be either. A real service resolves the principal from its own
  authentication inside `authenticate { }`; that principal becomes
  the turn's owner or the decider, and another principal's turn
  answers 404.
- How the requester hands the `approvalRef` to the approver (a task,
  a message) is the application's; here you copy it.
- No real model and no real booking system: the model is scripted,
  and bookings are rows in a `demo_bookings` table.
- `kaitTurns`, the turn API and `kait-store-jdbc` are experimental;
  `kait-store-jdbc` is on Maven Central from 0.2.0-alpha.2.
