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
     * the store keeps apart and shows only as its alias. A `config.used` has in `refs`, as `config`, the document its
     * hash is of: the store keeps it once, for [runConfigurations], in the same write as the event.
     *
     * Throws [KaitConfigurationException] KAIT-E228 for an event the format does not have, a field its kind does not
     * list, a kind only the store records, or an [eventId] already recorded with other content; and
     * [ExecutionConflictException] (KAIT-E126) with [ExecutionConflictReason.RunNotFound] for a run the store does not
     * have, [ExecutionConflictReason.RunFinished] for a finished run, and [ExecutionConflictReason.StaleVersion] for a
     * leased run called from outside a live lease of it, as [RunLeases] refuses every change.
     */
    @ExperimentalKaitApi
    public suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject)

    /**
     * Returns the configurations run [runId] worked under, in the order it used them: each is what `manifest()` was
     * for the agent that started or resumed the run, one that did not change from one resume to the next is listed once,
     * and one the run came back to is listed again. So `size > 1` says that the run went on under another configuration.
     *
     * An element is null for work under a configuration that was not recorded: work of a version before the record named
     * one, or steps stored without an agent. A run of such a version that this one resumed has null first, and then the
     * configuration it was resumed under. The list is empty for a run that did nothing yet. One case is not told apart: a
     * durable step without a model or tool call, run by such a version in a run this one worked on before.
     *
     * A document holds what the application's code declares, such as the tools with their descriptions and schemas, the
     * limits and the class names of the stores; no prompt, key, URL or text of a run. The store keeps one document per
     * content for all runs, and keeps it after they are deleted.
     *
     * Throws [KaitConfigurationException] KAIT-E228 for a record this version cannot read or a document that is missing
     * or is not the one its hash names, and [ExecutionConflictException] (KAIT-E126) with
     * [ExecutionConflictReason.RunNotFound] for a run the store does not have. The default throws
     * [KaitConfigurationException] KAIT-E246, for a store that does not keep the documents: an empty list would say that
     * the run did nothing.
     */
    @ExperimentalKaitApi
    public suspend fun runConfigurations(runId: String): List<JsonObject?> = throw KaitConfigurationException(
        "KAIT-E246",
        "This store does not keep the configurations its runs used, so the ones of this run were not read. Use " +
            "InMemoryExecutionStore or JdbcExecutionStore, or implement runConfigurations in your store: keep the document " +
            "appendRunEvent gets in refs.config, or forward the call to the store yours wraps.",
    )
}
