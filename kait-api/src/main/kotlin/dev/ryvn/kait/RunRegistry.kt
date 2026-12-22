@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Experimental: runs each turn of [agent] once under a caller-supplied run id and lets any number of observers watch it
 * by that id; observing never runs anything.
 *
 * - In-process only. Runs, their events and their ids live in this object: another process, or this one after a
 *   restart, does not know them, and a start there runs the turn again. Across processes and restarts only a write
 *   tool's idempotency key prevents a second effect.
 * - Runs execute in [scope], not in the caller or an observer: a run completes with nobody observing, and an observer
 *   that stops never cancels it. Only [cancel], [close] or cancelling [scope] does.
 * - Each run keeps its last [maxEventsPerRun] events. An observer that asks for, or falls behind to, an event no longer
 *   kept gets [RunEventGapException] naming the first missing sequence; no event is skipped silently.
 * - A finished run stays observable, and a start with its id attaches to it, for [retention]; then it is forgotten and
 *   its id would start a new run. At most [maxRuns] runs are held: a full registry forgets its oldest finished run
 *   first, and refuses a start with [RunCapacityException] (KAIT-E131) when every run is unfinished.
 * - Run ids are global in a registry. Namespace them per user when several users share it, as the Ktor run routes do.
 * - A run records the writes whose handler it called. An observer that gets the run's failure is told them first,
 *   through the [WriteCallRecorder] in its own context, so it can tell a failure after a write from one before any.
 */
@ExperimentalKaitApi
public class RunRegistry<C>(
    private val agent: Agent<C>,
    scope: CoroutineScope,
    /** Events kept per run for observers that join late or reconnect; default 1024. */
    public val maxEventsPerRun: Int = 1024,
    /** How long a finished run stays observable; default 5 minutes. */
    public val retention: Duration = 5.minutes,
    /** Most runs held at once, unfinished or retained; default 1000. */
    public val maxRuns: Int = 1000,
) {
    private val runScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val runs = HashMap<String, RegisteredRun>()
    private val finished = LinkedHashSet<RegisteredRun>()
    private var generations = 0L
    private var closed = false

    init {
        require(maxEventsPerRun > 0) { "maxEventsPerRun must be positive; got $maxEventsPerRun." }
        require(retention.isFinite() && !retention.isNegative()) {
            "retention must be zero or more, and finite; got $retention. Pass Duration.ZERO to forget a run as soon as " +
                "it finishes."
        }
        require(maxRuns > 0) { "maxRuns must be positive; got $maxRuns." }
    }

    /**
     * Starts the run [runId] in the registry's scope and returns true; when [runId] is already held with the same
     * [message] and [conversationId], returns false and runs nothing. A different request under a held id throws
     * [RunStartConflictException], and a new run after [close] throws [RunCapacityException]. [context] is used only by
     * the start that creates the run.
     *
     * The run is charged to every [withBudget] scope around this call, also after it returned, as an invoke there
     * would be. It inherits nothing else from the caller: it is its own run, with its own id, deadline and provider
     * attempt count, and not part of a caller's run scope or durable step.
     */
    public suspend fun start(message: String, context: C, runId: String, conversationId: String? = null): Boolean {
        require(runId.isNotBlank()) {
            "RunRegistry.start needs a non-blank runId: derive it from the request's intent, such as a booking id."
        }
        val budget = inheritedBudget(currentCoroutineContext()[BudgetScope])
        val run = synchronized(runs) {
            runs[runId]?.let { held ->
                if (held.message != message || held.conversationId != conversationId) {
                    throw RunStartConflictException(runId)
                }
                return false
            }
            if (closed) throw startAfterClose(runId, maxRuns)
            if (runs.size >= maxRuns) {
                val oldest = finished.firstOrNull() ?: throw RunCapacityException(runId, maxRuns)
                forget(oldest)
            }
            RegisteredRun(runId, ++generations, message, conversationId, maxEventsPerRun).also { run ->
                run.job = runScope.launch(budget + run.writes, start = CoroutineStart.LAZY) {
                    run.record { agent.stream(message, context, runId, conversationId) }
                }
                runs[runId] = run
            }
        }
        run.job.invokeOnCompletion { cause -> ended(run, cause) }
        run.job.start()
        return true
    }

    /** The caller's budget meters on top of any the registry's scope has, or nothing to add when the caller has none. */
    private fun inheritedBudget(caller: BudgetScope?): CoroutineContext {
        if (caller == null) return EmptyCoroutineContext
        val own = runScope.coroutineContext[BudgetScope]?.meters.orEmpty()
        return BudgetScope(own + caller.meters.filter { meter -> own.none { it === meter } })
    }

    /**
     * The events of run [runId] from [fromSequence] on: the kept ones, then live ones, ending after `Completed`, or
     * throwing the run's failure after the events before it ([RunCancelledException] for a cancelled run); null when
     * no such run is held. An event that is no longer kept throws [RunEventGapException]. Before it throws the run's
     * failure, the flow tells the [WriteCallRecorder] of the collector's context each write the run called.
     */
    public fun observe(runId: String, fromSequence: Long = 0): Flow<AgentEvent>? {
        val run = synchronized(runs) { runs[runId] } ?: return null
        return run.events(fromSequence)
    }

    /** Cancels the unfinished run [runId] and returns true, and its observers get [RunCancelledException]; false when no such run is held or it already finished. */
    public fun cancel(runId: String): Boolean {
        val run = synchronized(runs) { runs[runId] } ?: return false
        if (run.isFinished) return false
        run.job.cancel()
        return true
    }

    /**
     * Ends the registry for a shutdown: refuses new runs from now on, waits up to [grace] for the unfinished ones, then
     * cancels the rest as [cancel] does and returns without waiting for them. Held runs stay observable for their
     * [retention]. Cancelling this call cancels the unfinished runs at once.
     */
    public suspend fun close(grace: Duration = 10.seconds) {
        require(grace.isFinite() && !grace.isNegative()) { "grace must be zero or more, and finite; got $grace." }
        val jobs = synchronized(runs) {
            closed = true
            runs.values.map { it.job }
        }
        try {
            withTimeoutOrNull(grace) { jobs.joinAll() }
        } finally {
            jobs.forEach { it.cancel() }
        }
    }

    private fun ended(run: RegisteredRun, cause: Throwable?) {
        run.finish(if (cause is CancellationException) RunCancelledException(run.runId) else cause)
        synchronized(runs) {
            if (runs[run.runId] === run) finished += run
        }
        val runId = run.runId
        val generation = run.generation
        runScope.launch {
            delay(retention)
            synchronized(runs) { runs[runId]?.takeIf { it.generation == generation }?.let(::forget) }
        }
    }

    private fun forget(run: RegisteredRun) {
        if (runs[run.runId] === run) runs.remove(run.runId)
        finished -= run
    }

    private class RegisteredRun(
        val runId: String,
        val generation: Long,
        val message: String,
        val conversationId: String?,
        private val capacity: Int,
    ) {
        lateinit var job: Job
        private val called = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, String>>()

        /** Records each write the run's tools are about to run, for observers of its failure. */
        val writes: WriteCallRecorder = WriteCallRecorder { name, key -> called += name to key }
        private val kept = ArrayDeque<AgentEvent>()
        private var firstKept = 0L
        private var next = 0L
        private var done = false
        private var failure: Throwable? = null
        private val changes = MutableStateFlow(0L)

        val isFinished: Boolean
            get() = synchronized(this) { done }

        suspend fun record(events: () -> Flow<AgentEvent>) {
            try {
                events().collect { append(it) }
                finish(null)
            } catch (e: CancellationException) {
                if (currentCoroutineContext().isActive) {
                    // Nobody cancelled the run: a time limit or a cancelled job of the agent's own ended it.
                    finish(IllegalStateException("Run '$runId' was cut off by a time limit or a cancelled job of its own: ${e.message}", e))
                    return
                }
                finish(RunCancelledException(runId))
                throw e
            } catch (e: Exception) {
                finish(e)
            }
        }

        fun finish(error: Throwable?) {
            synchronized(this) {
                if (done) return
                done = true
                failure = error
                changes.value += 1
            }
        }

        private fun append(event: AgentEvent) {
            synchronized(this) {
                kept.addLast(event)
                next += 1
                if (kept.size > capacity) {
                    kept.removeFirst()
                    firstKept += 1
                }
                changes.value += 1
            }
        }

        fun events(fromSequence: Long): Flow<AgentEvent> {
            val known = synchronized(this) { next }
            require(fromSequence in 0..known) {
                "fromSequence $fromSequence is outside run '$runId', which has events 0 until $known so far; pass 0, " +
                    "or the sequence after the last event you received."
            }
            return flow {
                var cursor = fromSequence
                while (true) {
                    val seen = changes.value
                    val batch: List<AgentEvent>
                    val ended: Boolean
                    val error: Throwable?
                    synchronized(this@RegisteredRun) {
                        if (cursor < firstKept) throw RunEventGapException(runId, cursor, firstKept)
                        batch = kept.subList((cursor - firstKept).toInt(), kept.size).toList()
                        ended = done
                        error = failure
                    }
                    for (event in batch) emit(event)
                    cursor += batch.size
                    if (ended) {
                        if (error != null) {
                            currentCoroutineContext()[WriteCallRecorder]?.let { observer ->
                                called.forEach { (name, key) -> observer.record(name, key) }
                            }
                            throw error
                        }
                        return@flow
                    }
                    if (batch.isEmpty()) changes.first { it != seen }
                }
            }
        }
    }
}

/**
 * The run was already started under this id with a different request (KAIT-E129); this request was not run.
 * Outcome `ConfigurationError`: reusing a run id for another request is API misuse, not a rejection by a tool or
 * guardrail.
 */
@ExperimentalKaitApi
public class RunStartConflictException(
    /** Id of the run already held. */
    public val runId: String,
) : KaitException(
    "Run '$runId' was already started with a different message or conversation id; this request was not run. " +
        "Repeat the original request to attach to the run, or use a new run id for a new request.",
    outcome = RunOutcome.ConfigurationError,
    code = "KAIT-E129",
)

/**
 * The registry holds [maxRuns] unfinished runs or was closed, so run [runId] was not started (KAIT-E131). Outcome
 * `BudgetExceeded`: a limit refused the start and nothing ran, so the same start may succeed once a run finishes, or
 * on another instance.
 */
@ExperimentalKaitApi
public class RunCapacityException internal constructor(
    /** Run that was not started. */
    public val runId: String,
    /** The registry's maxRuns. */
    public val maxRuns: Int,
    message: String,
) : KaitException(message, outcome = RunOutcome.BudgetExceeded, code = "KAIT-E131") {
    public constructor(runId: String, maxRuns: Int) : this(
        runId,
        maxRuns,
        "RunRegistry holds $maxRuns unfinished runs, its maxRuns, and forgets only finished ones; run '$runId' was not " +
            "started. Raise maxRuns, or start it again after a run finishes.",
    )
}

private fun startAfterClose(runId: String, maxRuns: Int) = RunCapacityException(
    runId,
    maxRuns,
    "RunRegistry was closed for a shutdown and starts no new run; run '$runId' was not started. Start it on another " +
        "instance, or after the restart.",
)

/**
 * An observer needs run events that are no longer kept (KAIT-E128); [firstMissingSequence] is the first it cannot
 * get. Outcome `BudgetExceeded`: the registry's event limit (`maxEventsPerRun` or retention) stopped this observer;
 * the run itself is not affected.
 */
@ExperimentalKaitApi
public class RunEventGapException(
    /** Run being observed. */
    public val runId: String,
    /** Sequence of the first event the observer cannot get. */
    public val firstMissingSequence: Long,
    /** Sequence of the oldest event still kept. */
    public val firstKeptSequence: Long,
) : KaitException(
    "Run '$runId' no longer keeps events before sequence $firstKeptSequence, so this observer cannot get the events " +
        "from sequence $firstMissingSequence on; none was skipped silently. Read the run's outcome from its result or " +
        "conversation history, observe again from $firstKeptSequence only if the missing events do not matter, or " +
        "raise maxEventsPerRun.",
    outcome = RunOutcome.BudgetExceeded,
    code = "KAIT-E128",
)

/**
 * The run was cancelled before it finished (KAIT-E130). Outcome `UnknownOutcome`: tools it already started may
 * have taken effect, so check them by their idempotency keys before running the request again.
 */
@ExperimentalKaitApi
public class RunCancelledException(
    /** Run that was cancelled. */
    public val runId: String,
) : KaitException(
    "Run '$runId' was cancelled before it finished. Tools it already started may have taken effect: check them by " +
        "their idempotency keys before running the request again under a new run id.",
    outcome = RunOutcome.UnknownOutcome,
    code = "KAIT-E130",
)
