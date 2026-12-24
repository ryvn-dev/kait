@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.DurableStepFailedException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.Usage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** The most turn steps one run holds, started and completed together; a failed one takes no place. Not measured. */
internal const val MAX_TURN_STEPS: Long = 64

/**
 * The turn steps of the run scopes that [scopeAgent] opens with [context]: each is one turn of an agent in a run of its own,
 * as a child agent's is, whose id comes from the step's place, so a later entry finds the same turn. The scope's run holds
 * the step: started with the turn's run id once that run exists, and ended with the turn's answer once the turn did.
 */
internal class TurnSteps<C>(private val scopeAgent: LoopAgent<C>, private val context: C) {
    /**
     * The turn of step [step] of the run [plan] holds, started with [message] for [owner] on [other], the scope's own agent when
     * null: read back when it ended, and continued from where it is otherwise.
     */
    suspend fun run(plan: DurableRunState?, step: StepKey, other: Agent<C>?, message: String, owner: TurnOwner): Turn {
        refuseInReadStep("Turn step '${step.id}'")
        val state = plan ?: throw KaitConfigurationException(
            "KAIT-E210",
            "turnStep '${step.id}' needs an execution store, but this run scope has none, so its turn could not be found again " +
                "and nothing ran. Open the scope with runScope(executionStore, runId, context) using a stable run id.",
        )
        currentCoroutineContext()[DurableStepElement]?.takeIf { it.state === state }?.let { throw inDurableStep(state.runId, step, it.step) }
        val agent = if (other == null) scopeAgent else builtInAgent(other) ?: throw foreignAgent(step)
        val store = agent.executionStore?.takeIf(state::isIn) as? RunLeases ?: throw otherStore(step, agent.executionStore, state)
        if (agent.height + 1 > MAX_CHILD_DEPTH) {
            throw KaitConfigurationException(
                "KAIT-E216",
                "turnStep '${step.id}' was given an agent whose child agents nest ${agent.height} deep. A turn step is one level " +
                    "itself, and at most $MAX_CHILD_DEPTH are allowed, so nothing ran. Give it an agent that nests one level less.",
            )
        }
        return TurnStepCall(state, store, agent, step, message, owner).enter()
    }

    /** One entry of turn step [step] of the run [plan] holds; [store] has both runs. */
    private inner class TurnStepCall(
        private val plan: DurableRunState,
        private val store: RunLeases,
        private val agent: LoopAgent<C>,
        private val step: StepKey,
        private val message: String,
        private val owner: TurnOwner,
    ) {
        private val turnId = turnStepRunId(plan.runId, step)
        private val bound = boundToHash(
            buildJsonObject {
                put("message", message)
                put("principal", owner.principal)
                put("tenant", owner.tenant)
            },
        )
        private val link = ChildLink(plan.runId, 0, 0, step.id, childBinding(step.id, message, agent.declaredTools, owner), depth = 1, step)

        suspend fun enter(): Turn {
            val started = plan.mutex.withLock {
                val stored = plan.loadOrCreate()
                val record = stored.turnRecord(step)
                val recorded = (record?.intent as? JsonObject).textField("boundTo")
                if (record != null && recorded != bound) throw otherTurn(plan.runId, record)
                if (record != null && record !is StepRecord.Started) {
                    // A finished run has no worker to fence, and its lease is gone: what it recorded stays readable.
                    if (stored.run.status != RunStatus.Finished) plan.checkLease()
                    return ended(record)
                }
                requireOpen(stored, record)
                // Entered before anything suspends: another scope of this process that enters the same step is told so.
                if (!plan.enterIfFree(step)) throw heldElsewhere(startedHere = record != null && plan.startedHere(step))
                record != null
            }
            try {
                return goOn(started)
            } finally {
                plan.leave(step)
            }
        }

        /**
         * Refuses a run that is finished, that another process moved on or whose lease is not held; and for a step that is not
         * started yet ([record] is null) one that was asked to stop. The turn of a started step reads that request itself.
         */
        private suspend fun requireOpen(stored: StoredRun, record: StepRecord?) {
            val refusal = when {
                stored.run.status == RunStatus.Finished -> ExecutionConflictReason.RunFinished
                stored.run.version != plan.version -> ExecutionConflictReason.StaleVersion
                else -> null
            }
            if (refusal != null) {
                val conflict = ExecutionConflictException(
                    plan.runId, refusal, expectedVersion = plan.version, actualVersion = stored.run.version,
                    step = step.takeIf { record != null && refusal == ExecutionConflictReason.RunFinished },
                )
                // Whoever started the step since this scope read the run may run its turn now: that says more than the version.
                if (record != null && refusal == ExecutionConflictReason.StaleVersion) underTurnLease { throw conflict }
                throw conflict
            }
            plan.checkLease()
            if (record == null) plan.requireNoStop(step)
        }

        /** Continues the turn from where its run is, which it creates for a step that is not [started]. */
        private suspend fun goOn(started: Boolean): Turn {
            if (!started) requireRoom()
            val turn = store.loadRun(turnId)
            if (turn == null && started) throw gone()
            // A finished run is only read: its lease is refused, and it holds what the turn came to.
            if (turn != null && turn.run.status == RunStatus.Finished) {
                if (!started) start()
                return settle(turn)
            }
            if (turn != null && started && turn.run.status == RunStatus.Waiting) {
                val pending = agent.pendingIn(store, turn)
                if (pending.isNotEmpty()) {
                    requireSameAgent(turn)
                    plan.woken = true
                    return agent.waitingAt(turnId, pending)
                }
            }
            return underTurnLease {
                val stored = store.loadRun(turnId)
                val session = when {
                    stored == null && started -> throw gone()
                    stored == null -> agent.openChild(store, turnId, message, owner, TurnLineage(leased = true, link))
                    else -> {
                        requireSameAgent(stored)
                        agent.reopenChild(store, plan.runId, turnId, stored, link, owner, context)
                    }
                }
                if (started) plan.mutex.withLock { plan.wake() } else start()
                tellLinked()
                // What was reconciled since the turn stopped is recorded before anything goes on after it.
                if (stored != null) tellWrites(writesUnder(stored).filter { it.outcome != ToolCallOutcome.Unknown })
                runTurn(session)
            }
        }

        /** KAIT-E126 (`LimitReached`) when the run holds [MAX_TURN_STEPS] turn steps, before the run of one more is created. */
        private suspend fun requireRoom() {
            val total = plan.store.limitTotal(turnStepsKey(plan.runId))
            if (total.used + total.held >= MAX_TURN_STEPS) {
                throw ExecutionConflictException(plan.runId, ExecutionConflictReason.LimitReached, step = step)
            }
        }

        /** Runs [block] under the lease of the turn's run, below that of the scope's; another worker that holds it holds the step. */
        private suspend fun underTurnLease(block: suspend () -> Turn): Turn {
            val ancestry = ChildAncestry(store, plan.runId, currentCoroutineContext()[ChildAncestry])
            ancestry.check()
            var entered = false
            return try {
                withContext(ancestry) {
                    store.withRunLease(turnId) {
                        entered = true
                        block()
                    }
                }
            } catch (e: ExecutionConflictException) {
                // One that finished the turn since it was read still has to record the step's end.
                val held = e.reason == ExecutionConflictReason.StepRunning || e.reason == ExecutionConflictReason.RunFinished
                throw if (entered || !held) e else heldElsewhere(startedHere = false).apply { addSuppressed(e) }
            }
        }

        private fun heldElsewhere(startedHere: Boolean): ExecutionConflictException =
            stepConflict(plan.runId, ExecutionConflictReason.StepRunning, step, startedHere, leaseUntil = null)

        private fun gone() = ExecutionConflictException(turnId, ExecutionConflictReason.RunNotFound, step = step)

        /** KAIT-E221 unless the turn in [stored] was started on an agent with this one's tools. */
        private fun requireSameAgent(stored: StoredRun) {
            if (link.sameAs(TurnCheckpoint.decodeTurn(turnId, stored.run.state).lineage.child)) return
            throw changedSetup(
                turnId, "it is the turn of step '${step.id}' of run '${plan.runId}', and the agent of that step had other tools",
            )
        }

        /** Records the step's start, which names the turn's run: from then on every entry finds that run. */
        private suspend fun start() {
            plan.recorder?.useConfiguration()
            plan.mutex.withLock { plan.startStep(step, turnStepIntent(plan.runId, step, bound, turnId), entered = true) }
        }

        /** Runs the turn of [session] and records what it came to, when it ended. */
        private suspend fun runTurn(session: TurnSession): Turn {
            val result = try {
                agent.runChild(session, message, context)
            } catch (e: Throwable) {
                if (isFatal(e)) throw e
                if (keepsTurn(e)) {
                    tellOpenWrites(e)
                    throw e
                }
                failed(e)
                throw e
            }
            return when (val turn = agent.turnOf(session, result)) {
                is Turn.AwaitingApproval -> turn.also { plan.woken = true }
                is Turn.Stopped -> {
                    plan.stopAsked()
                    if (turn.request.resumable) plan.woken = true else finishedTurn()?.let { end(store.turnStepEndOf(it)) }
                    turn
                }
                is Turn.Completed -> {
                    end(TurnStepEnd(completed = true, toolStepPayload(ToolCallOutcome.Completed, turn.result.text), emptyList()))
                    turn
                }
            }
        }

        private suspend fun finishedTurn(): StoredRun? = store.loadRun(turnId)?.takeIf { it.run.status == RunStatus.Finished }

        /** Records the step as failed when [failure] finished the turn. One whose run is still open goes on in the next entry. */
        private suspend fun failed(failure: Throwable) {
            try {
                finishedTurn()?.let { end(store.turnStepEndOf(it)) }
            } catch (e: Throwable) {
                if (isFatal(e)) throw e
                if (e !== failure) failure.addSuppressed(e)
            }
        }

        /** What the finished run [turn] says the turn came to, once the step is recorded so. */
        private suspend fun settle(turn: StoredRun): Turn {
            plan.recorder?.quietly(null) { tellLinked() }
            val end = store.turnStepEndOf(turn)
            end(end)
            return if (end.completed) completed(end.payload) else failedBefore(end.payload)
        }

        /** Records the end [end] of the step, and first in the run's record what is told of the turn there. */
        private suspend fun end(end: TurnStepEnd) {
            tellWrites(end.writes)
            tell("child.returned", listOf("childRecordId" to recordIdOf(turnId)), "child.returned")
            recordKnownEnd {
                plan.mutex.withLock { if (end.completed) plan.completeStep(step, end.payload) else plan.failStep(step, end.payload) }
            }
        }

        private suspend fun ended(record: StepRecord): Turn = when (record) {
            is StepRecord.Completed -> completed(record.result)
            is StepRecord.Failed -> failedBefore(record.error)
            is StepRecord.Started -> throw IllegalStateException("A started step has no end.")
        }

        private fun completed(payload: JsonElement): Turn {
            val text = (payload as? JsonObject)?.takeIf { it.numberField("v") == 1 }.textField("text") ?: throw unreadableAnswer(plan.runId, step)
            return agent.completedWith(AgentResult(text, emptyList(), Usage(), FinishReason.Stop).withRunId(turnId))
        }

        /** The request that ended the turn, for one that was stopped; any other failure is thrown. */
        private suspend fun failedBefore(payload: JsonElement): Turn {
            if ((payload as? JsonObject).textField("type") == STOPPED) plan.stopRequestOf(turnId)?.let { return agent.stoppedAt(turnId, it) }
            throw DurableStepFailedException(plan.runId, step, recordedMessage(payload))
        }

        private suspend fun writesUnder(turn: StoredRun): List<ChildWrite> =
            store.writesOf(turn, if (agent.lastDelegatingStep < 0) -1 else TurnCheckpoint.stepOf(turn.run.state))

        /** Tells the run's record, once, which run holds the turn of this step. */
        private suspend fun tellLinked() {
            val recorder = plan.recorder ?: return
            recorder.append("child.linked", listOf("childRecordId" to (recordIdOf(turnId) ?: return)), stepSource(step), eventId("child.linked"))
        }

        private suspend fun tellWrites(writes: List<ChildWrite>, failure: Throwable? = null) {
            if (writes.isEmpty() || plan.recorder == null) return
            val recordId = recordIdOf(turnId) ?: return
            for (write in writes) {
                val fields = listOf(
                    "childRecordId" to recordId, "childRun" to write.runId, "tool" to write.tool, "childStep" to write.step,
                    "outcome" to write.outcome.name,
                )
                if (!tell("child.write", fields, "child.write:${write.runId}:${write.step}:${write.outcome}", failure)) return
            }
        }

        /** Tells the run's record of the writes without a known outcome that the turn stopped with, as it stopped with [failure]. */
        private suspend fun tellOpenWrites(failure: Throwable) {
            plan.recorder?.quietly(failure) {
                val open = store.loadRun(turnId)?.let { writesUnder(it) }.orEmpty().filter { it.outcome == ToolCallOutcome.Unknown }
                tellWrites(open, failure)
            }
        }

        /** Records an event of the turn in the run's record. A full record takes none, and the step's end is recorded all the same. */
        private suspend fun tell(kind: String, fields: List<Pair<String, Any?>>, name: String, failure: Throwable? = null): Boolean =
            plan.recorder?.appendQuietly(failure, kind, fields, stepSource(step), eventId(name)) ?: true

        private fun eventId(name: String): String = UUID.nameUUIDFromBytes("$turnId:$name".toByteArray()).toString()

        private suspend fun recordIdOf(runId: String): String? =
            ((store as? RunRecords)?.runRecord(runId)?.get("recordId") as? JsonPrimitive)?.content
    }
}

/** The key of the stored total that counts the turn steps of run [runId]; the hash of an id too long for a key. */
internal fun turnStepsKey(runId: String): String = "turnSteps:" + if (isTotalKey("turnSteps:$runId")) runId else sha256Hex(runId)

/** The intent turnStep records when it starts step [step] of run [runId], bound to [bound], whose turn is run [turnId]. */
internal fun turnStepIntent(runId: String, step: StepKey, bound: String, turnId: String): JsonObject = buildJsonObject {
    put("step", step.id)
    put("version", step.version)
    put("boundTo", bound)
    put("turn", turnId)
    put(
        "limits",
        buildJsonArray {
            add(
                buildJsonObject {
                    put("name", "turnSteps")
                    put("key", turnStepsKey(runId))
                    put("amount", 1)
                    put("max", MAX_TURN_STEPS)
                },
            )
        },
    )
}

/** What a turn step ends with: its payload, and the [writes] below it that the record of the scope's run is told of. */
internal class TurnStepEnd(val completed: Boolean, val payload: JsonObject, val writes: List<ChildWrite>)

/** The failure type of a turn step whose turn a request to stop ended, where the runtime records an exception's class. */
private const val STOPPED = "Stopped"

/** The end of the step whose turn is the finished run [turn], from the receipt it keeps, or from its steps when it was given up. */
internal suspend fun ExecutionStore.turnStepEndOf(turn: StoredRun): TurnStepEnd {
    val turnId = turn.run.runId
    val hasReceipt = (turn.run.state as? JsonObject)?.get("receipt") is JsonObject
    val receipt = if (hasReceipt) TurnCheckpoint.finishedChild(turnId, turn.run.state)?.second else null
    val known = receipt ?: receiptOfAbandoned(turn, code = null)
    if (known.completed) {
        val unknown = known.writes.orEmpty().filter { it.outcome == ToolCallOutcome.Unknown }
        return TurnStepEnd(true, toolStepPayload(ToolCallOutcome.Completed, known.text), unknown)
    }
    val writes = known.writes.orEmpty()
    fun tools(outcome: ToolCallOutcome): String? =
        writes.filter { it.outcome == outcome }.map { "'${it.tool}'" }.distinct().joinToString(", ").ifEmpty { null }
    val stopped = stopIdIn(turn.run.state) != null
    val why = when {
        stopped -> "Someone asked for its turn to stop."
        known.code != null -> "Its turn failed for good with ${known.code}."
        else -> "Its turn was given up before it had an answer."
    }
    val message = listOfNotNull(
        why, "The turn is run '$turnId'.",
        tools(ToolCallOutcome.Completed)?.let { "Of its write tools, these took effect: $it." },
        tools(ToolCallOutcome.Unknown)?.let { "No result was recorded for these write tools, which may have taken effect: $it." },
    ).joinToString(" ")
    return TurnStepEnd(false, durableFailurePayload(if (stopped) STOPPED else "Turn", known.code, message), writes)
}

/** The runs that hold the turns of the turn steps of [this] run, those that ended too. */
internal fun StoredRun.turnStepRuns(): List<String> = steps.filter { it.kind == StepKind.Turn }.mapNotNull { it.turnRunId }

/**
 * Run [stored] once each started turn step of it whose turn is finished is recorded with what that turn came to, which no
 * scope came to do. A step whose turn is still open stays started.
 */
internal suspend fun ExecutionStore.settleTurnSteps(stored: StoredRun): StoredRun {
    var version = stored.run.version
    for (record in stored.outcomeUnknown) {
        val turnId = record.turnRunId?.takeIf { record.kind == StepKind.Turn } ?: continue
        val turn = loadRun(turnId)?.takeIf { it.run.status == RunStatus.Finished } ?: continue
        val end = turnStepEndOf(turn)
        version = if (end.completed) {
            completeStep(stored.run.runId, record.step, end.payload, version)
        } else {
            failStep(stored.run.runId, record.step, end.payload, version)
        }
    }
    return if (version == stored.run.version) stored else loadRun(stored.run.runId) ?: stored
}

private fun stepName(runId: String?, step: StepKey) = "step '${step.id}' version ${step.version} of run '$runId'"

private fun inDurableStep(runId: String, step: StepKey, enclosing: StepKey) = KaitConfigurationException(
    "KAIT-E254",
    "turnStep '${step.id}' was called in the block of durable ${stepName(runId, enclosing)}, so it did not run: a durable step's " +
        "block runs once, and a turn may wait for a person and go on in a later entry. Call it beside the durable step; both " +
        "are steps of the same run.",
)

private fun foreignAgent(step: StepKey) = KaitConfigurationException(
    "KAIT-E219",
    "turnStep '${step.id}' was given an agent that createAgent { } of kait-core did not build, so nothing ran. Pass an agent built " +
        "with createAgent { } (or createAgent<C> { }); the turn of a wrapper or of another runtime's agent cannot be continued " +
        "as a step.",
)

/** KAIT-E220: the agent's [store] is not the one [plan] is in, or has no run leases. */
private fun otherStore(step: StepKey, store: ExecutionStore?, plan: DurableRunState): KaitConfigurationException {
    val (problem, fix) = when {
        store == null -> "this agent has no execution store" to "Set executionStore in createAgent { } of that agent"
        !plan.isIn(store) -> "this agent has another execution store" to "Give both the same store instance"
        else -> "that store has no run leases" to
            "Use InMemoryExecutionStore or JdbcExecutionStore, or in a store that wraps one declare RunLeases and delegate to it"
    }
    return KaitConfigurationException(
        "KAIT-E220",
        "turnStep '${step.id}' keeps the turn in the execution store its run scope was opened with, but $problem, so nothing ran. $fix.",
    )
}

private fun otherTurn(runId: String, record: StepRecord) = KaitConfigurationException(
    "KAIT-E133",
    "Turn ${stepName(runId, record.step)} is recorded for another message or owner, so nothing ran and its turn, run " +
        "'${record.turnRunId}', is as it was. A step id and version are one turn: enter the run with the message and owner of the " +
        "first call, or use a new step id for a new turn. When a model wrote the message, keep what it wrote in a readStep, so " +
        "that every entry reads the same.",
)

private fun unreadableAnswer(runId: String, step: StepKey) = KaitConfigurationException(
    "KAIT-E132",
    "Turn ${stepName(runId, step)} has a recorded result without an answer's text, so it was not returned and nothing ran. " +
        "turnStep records {\"v\":1,\"outcome\":\"completed\",\"text\":<answer>}. A recorded result is final: correct it in the store itself.",
)

/** KAIT-E255: [call] would continue run [turnId], the turn of [step] of run scope [planId], without that step. */
internal fun resumedAlone(turnId: String, planId: String?, step: StepKey, call: String) = KaitConfigurationException(
    "KAIT-E255",
    "$call was called for run '$turnId', which holds the turn of ${stepName(planId, step)}, so nothing ran: that step has to record " +
        "the answer. Record decisions with decide('$turnId', owner, ...), then open the run scope of run '$planId' again; its " +
        "turnStep goes on with this turn.",
)

/** KAIT-E255: [call] would end [step] of run [runId] while its turn, run [turnId], is still open. */
internal fun turnStillOpen(runId: String, step: StepKey, turnId: String, status: RunStatus, call: String, otherwise: String) =
    KaitConfigurationException(
        "KAIT-E255",
        "$call changed nothing: ${stepName(runId, step)} is a turn step whose turn, run '$turnId', is not recorded there yet (its " +
            "status is $status). Open the run scope of run '$runId' again, whose turnStep goes on with it$otherwise.",
    )
