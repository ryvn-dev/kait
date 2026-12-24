package dev.ryvn.kait

import kotlinx.serialization.json.JsonObject

/**
 * An [ExecutionStore] that keeps, for each run, the ordered events behind its state, so that one call tells a person
 * what happened to a run that stopped: [runRecord].
 *
 * - The store records its own events in the same write as the change they describe: the run created, paused,
 *   resumed, saved and finished, steps started, completed and failed, approvals requested, decided and used, and run
 *   leases taken, lost and given up. A change that did not commit records nothing, and nothing is recorded for a change
 *   the store refused.
 * - An agent with this store records the rest through [appendRunEvent], with no setting to turn on: model calls and
 *   their attempts, retries, each tool call's moves through the transition table of docs/tool-operation-states.md, and
 *   how each segment of the run ended. Recording an event is one more write to the store; docs/stores.md counts them.
 * - Events hold no text from the run: no prompt, model output, argument, result, user id, exception message, lease
 *   nonce, idempotency key, or run, step or approval id. Steps, approvals and declared idempotency keys appear as
 *   aliases numbered per run (`o1`, `a1`, `k1`); model and tool calls as random ids; errors as their KAIT-E code. The
 *   one exception is `child.write`, which names a write of a child agent that took effect or may have by the child's
 *   run id, the tool's name and the step's id, so that a person can find it.
 * - A record keeps the events of a run for as long as the store keeps the run, and goes with it. A finished run's
 *   record is sealed: nothing is added after `run.finished`.
 * - The runtime finds this interface with an `is` check on the store it was given. A store that wraps one and does not
 *   implement it itself, as `class Mine(inner: ExecutionStore) : ExecutionStore by inner` does not, turns the agent's
 *   part of the record off without an error: implement it and forward to the wrapped store (docs/stores.md, "Wrapping
 *   a store").
 */
@ExperimentalKaitApi
public interface RunRecords : ExecutionStore {
    /**
     * Returns the record of run [runId]: `summary` first, holding `status`, `lastCode`, `next` and `uncertain`, then
     * `read`, `format`, `table`, `recordId`, `coverage`, `through` (the last sequence, -1 for none) and `events` in
     * sequence order, each with `seq`, `atMs` on the store's time and `kind`. `next` is one of `reconcile`, `wait`,
     * `inspect`, `decide`, `resume` and `done`, and `uncertain` lists the steps and tool calls whose write may have
     * landed with no outcome recorded, oldest first; `childWrites`, there only when a child agent left such a write,
     * names each by the child's `runId`, the `tool` and the `step` (docs/durable-steps.md, "What happened to this
     * run?"). `read` holds what was true when the record was read and may change with time alone: `atMs`, `leaseLive`,
     * `stepLeaseLive`, `awaitingDecision`, `approvalExpired` and `runFinished`.
     *
     * It changes nothing, and checks every event against the format before it answers: a record this version cannot
     * read, or one with a missing sequence or a move the transition table does not have, throws
     * [KaitConfigurationException] KAIT-E228 naming the first bad event. A run the store does not have throws
     * [ExecutionConflictException] (KAIT-E126) with [ExecutionConflictReason.RunNotFound].
     */
    @ExperimentalKaitApi
    public suspend fun runRecord(runId: String): JsonObject

    /**
     * Records [event] as the next event of run [runId]. The runtime calls it; an application has no need to. [eventId]
     * is a new lowercase UUID; sending the same [eventId] with the same [event] again records nothing and returns.
     * [event] is `{"v":1,"kind":...,"data":{...},"refs":{...}}`: a kind the runtime records, the fields that kind lists
     * in docs/durable-steps.md, and in `refs` the private source key of an `op`, `approval`, `within` or `key`, which
     * the store keeps apart and shows only as its alias.
     *
     * Throws [KaitConfigurationException] KAIT-E228 for an event the format does not have, a field its kind does not
     * list, a kind only the store records, or an [eventId] already recorded with other content; and
     * [ExecutionConflictException] (KAIT-E126) with [ExecutionConflictReason.RunNotFound] for a run the store does not
     * have, [ExecutionConflictReason.RunFinished] for a finished run, and [ExecutionConflictReason.StaleVersion] for a
     * leased run called from outside a live lease of it, as [RunLeases] refuses every change.
     */
    @ExperimentalKaitApi
    public suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject)
}
