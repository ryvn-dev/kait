# Durable approval recipe

A payout that survives process restarts and waits for a human, built on the
experimental execution store (`kait-store-jdbc` on SQLite) and
`KaitRunScope.durableStep` and `KaitRunScope.callAfterApproval`. Copy and modify it for refunds, bookings, or any
write a person must approve before it happens.

Three phases, each safe to repeat with the same `runId`:

1. **Propose** — the model drafts the payout inside
   `durableStep("draft-payout", 1, boundTo = <the invoice>)`, so the same
   run id with another invoice fails with KAIT-E133 instead of returning
   the old draft. The draft is checked against the
   invoice (payee and amount) before anyone sees it, so the model cannot
   quietly change what will be paid. `callAfterApproval` then requests
   approval for exactly that draft as the `pay_invoice` write tool: the
   binding hashes the payout arguments and pins the principal, tenant, and
   invoice version. The tool is also declared with `requireApproval`, so a
   model that calls it by itself pays nothing. The run is left `Waiting`.
2. **Decide** — an approver approves or denies through the store; the
   requester is refused. Approvers
   act outside the run and need no run version. A decision is final, and an
   approval that expires undecided can no longer be decided or used.
3. **Execute** — calls `callAfterApproval` again with the same draft,
   principal, tenant, and invoice version. It pays only when the stored
   approval still permits that call, and records the receipt as the `pay`
   step, so repeating or resuming `execute` returns the stored receipt
   instead of paying again. Pending, denied, and expired approvals pay
   nothing; an approval for another tenant or invoice version is refused
   rather than silently replaced. When the payment service's reply is lost,
   `execute` answers `OutcomeUnknown`: the payment may have been made. Do not
   report it as refused or start another payout. Ask the payment service by
   the key `payout:<invoiceId>` and record its answer on the `pay` step, as in
   [Reconciling a started step](../../docs/durable-steps.md#reconciling-a-started-step).
   Until then `execute` throws `KAIT-E126` for this run.

Run it (scripted `FakeModel` unless `OPENAI_API_KEY` is set, default model
`gpt-6-luna`). The phases are separate commands on purpose — each one is a
new process over the same SQLite file (`durable-approval.db`, override with
`KAIT_EXAMPLE_DB`; delete the file to reset):

```bash
./gradlew :examples:durable-approval:run --args="propose"
./gradlew :examples:durable-approval:run --args="execute"   # still pending: pays nothing
./gradlew :examples:durable-approval:run --args="approve"
./gradlew :examples:durable-approval:run --args="execute"   # pays once
./gradlew :examples:durable-approval:run --args="execute"   # stored receipt, no second payment
./gradlew :examples:durable-approval:test
```

Or `./gradlew :examples:durable-approval:run` for the whole flow in one
process.

Tests cover proposing twice across a reopened SQLite store with one model
call, paying once across restarts and repeats, pending and denied approvals
paying nothing, the requester refused as approver, a model calling the
payment tool by itself paying nothing, an approval not covering another tenant or a newer invoice
version, expiry blocking both decision and payment, a model draft that
changes the amount never reaching approval (the failed step is final for
that `runId` — use a new one for a corrected proposal), a payment whose reply
is lost answered as unknown, a payment the service declines answered as refused,
and a pay step left `Started` by a crash refusing to pay again.

One more test searches with `verifyWrites` (stops, lost and late replies,
expired approvals, repeated calls) for a history where an invoice is paid
twice or without approval, or where an open payment is not reported. It runs
on an in-memory store with a counting stand-in for the payment service. This
search found a fault in this example itself: `execute` answered `Refused` for a
payment whose reply was lost. To run it alone and read what it searched:

```bash
./gradlew :examples:durable-approval:test --rerun --tests '*DurableApprovalTest.no stop*'
```

Decision notes: `runId` is the identity of the whole payout — reuse it to
resume, never for a different payout. The payment service receives
`payout:<invoiceId>` as its idempotency key, derived from the approved draft, so
it can pay an invoice once even across run ids. A crash after paying but before
recording the result leaves the step's outcome unknown: Kait refuses to run
it again (`KAIT-E126`), and reconciliation asks the payment service by that key. Approval
expiry is read from an injected `Clock`, so tests advance time instead of
sleeping. The execution store, `durableStep`, and `callAfterApproval` are experimental
(`@ExperimentalKaitApi`), as is `kait-store-jdbc` (on Maven Central from 0.2.0-alpha.2);
the same code works against PostgreSQL by swapping the data source and
`JdbcDialect`.
