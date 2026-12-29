@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

@Serializable
internal data class Reserve(val item: String)

/** A response that calls [calls], with the usage a provider reported for it. */
internal fun callsWithUsage(usage: Usage, vararg calls: ToolCall): ModelResponse =
    ModelResponse(Message.Assistant("", calls.toList()), usage, FinishReason.ToolCalls)

/** A call of child agent tool [name] with [message], as a parent's model makes it. */
internal fun delegate(id: String, name: String = "stock", message: String = "reserve the lamp"): ToolCall =
    ToolCall(id, name, buildJsonObject { put("message", message) })

/**
 * A shop whose parent agent hands stock work to a child agent, which reserves an item: the child's write. Every agent
 * built over one shop shares its scripts and its record of reservations, as agents of restarted processes would.
 */
internal class Shop {
    /** Every reservation the child's handler made, in order. */
    val reserved = CopyOnWriteArrayList<String>()

    /** Runs inside the reservation handler before it records the reservation. */
    @Volatile
    var onReserve: suspend () -> Unit = {}

    /** Runs before the child's model answers each request. */
    @Volatile
    var onChildModel: suspend () -> Unit = {}

    /** Runs before the parent's model answers each request. */
    @Volatile
    var onParentModel: suspend (ModelRequest) -> Unit = {}

    /** The domain version of every reservation that needs a person. */
    @Volatile
    var stock: String = "stock@1"

    val parentRequests = AtomicInteger()
    val childRequests = AtomicInteger()

    /** The parent's model: delegates first, then answers with what the child returned. */
    fun parentModel(name: String = "stock", message: String = "reserve the lamp"): ChatModel = FakeModel { request ->
        parentRequests.incrementAndGet()
        onParentModel(request)
        val output = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
        if (output == null) {
            callsWithUsage(Usage(10, 1), delegate("p1", name, message))
        } else {
            ModelResponse(Message.Assistant("parent got: ${output.text}"), Usage(10, 1))
        }
    }

    /** The child's model: reserves the lamp first, then answers. */
    fun childModel(): ChatModel = FakeModel { request ->
        childRequests.incrementAndGet()
        onChildModel()
        if (request.messages.none { it is Message.ToolOutput }) {
            callsWithUsage(Usage(5, 2), ToolCall("c1", "reserve", buildJsonObject { put("item", "lamp") }))
        } else {
            ModelResponse(Message.Assistant("reserved ${request.messages.filterIsInstance<Message.ToolOutput>().last().text}"), Usage(5, 2))
        }
    }

    /** The child agent over [store]; its reservation needs a manager's approval when [approval]. */
    fun child(
        store: ExecutionStore,
        approval: Boolean = false,
        model: ChatModel = childModel(),
        timeout: Duration? = null,
        extraTool: Boolean = false,
        configure: AgentBuilder<Customer>.() -> Unit = {},
    ): Agent<Customer> = createAgent<Customer> {
        this.model = model
        executionStore = store
        maxRetries = 0
        if (timeout != null) this.timeout = timeout
        configure()
        tools {
            val reserve: suspend (Reserve, Customer, String) -> String = { request, _, _ ->
                onReserve()
                reserved += request.item
                "the ${request.item}"
            }
            writeTool<Reserve>(
                "reserve", "Reserve an item",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { request, customer -> "reserve:${customer.principal}:${request.item}" },
                approval = if (!approval) null else requireApproval(
                    principal = { _, customer -> customer.principal },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> stock },
                    approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                    expiresIn = 30.minutes,
                ),
                handler = reserve,
            )
            if (extraTool) readTool<HotelSearch>("search_hotels", "Find hotels") { _ -> "none" }
        }
    }

    /** The parent agent over [store], handing work to [child] under the tool "stock". */
    fun parent(
        store: ExecutionStore,
        child: Agent<Customer>,
        model: ChatModel = parentModel(),
        timeout: Duration? = null,
        allow: suspend (String, Customer) -> ToolDecision = { _, _ -> ToolDecision.Allow },
        configure: AgentBuilder<Customer>.() -> Unit = {},
    ): Agent<Customer> = createAgent<Customer> {
        this.model = model
        executionStore = store
        maxRetries = 0
        if (timeout != null) this.timeout = timeout
        configure()
        childAgent("stock", child, "Reserves items in stock for the customer", allow)
    }
}

/** [store] as a process sees it whose [beforeSave] runs before each save of a run lands, and keeps it from landing by throwing. */
internal class WatchedStore(
    val store: InMemoryExecutionStore,
    var beforeSave: suspend (runId: String, status: RunStatus, state: JsonObject) -> Unit = { _, _, _ -> },
) : RunLeases by store {
    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
        beforeSave(runId, status, state as JsonObject)
        return store.saveRun(runId, status, state, expectedVersion)
    }
}

/**
 * [store] as a worker sees it that runs [taken] first under each run lease it takes, [givenUp] once it gave the lease up,
 * and [deciding] before a decision is recorded and again after it landed.
 */
internal class WatchedLeases(
    val store: InMemoryExecutionStore,
    val taken: suspend (runId: String) -> Unit = {},
    val givenUp: (runId: String) -> Unit = {},
    val deciding: suspend (landed: Boolean) -> Unit = {},
) : RunLeases by store {
    override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T {
        var held = false
        return try {
            store.withRunLease(runId) {
                held = true
                taken(runId)
                block()
            }
        } finally {
            if (held) givenUp(runId)
        }
    }

    override suspend fun decideApproval(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        approvers: suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean,
    ): ApprovalRecord? {
        deciding(false)
        return store.decideApproval(runId, approvalId, approved, decidedBy, approvers).also { deciding(true) }
    }
}

/**
 * [store] with a cut: once its [cutAt]th write committed, [job] is cancelled at that point, as a process that stops
 * right after the write; the next worker then resumes from what was written.
 */
internal class CutStore(val store: InMemoryExecutionStore) : RunLeases by store {
    val writes = AtomicInteger()

    @Volatile
    var cutAt: Int = 0

    @Volatile
    var job: Job? = null

    private suspend fun <T> write(block: suspend () -> T): T {
        val result = block()
        if (writes.incrementAndGet() == cutAt) {
            job?.cancel()
            currentCoroutineContext().ensureActive()
        }
        return result
    }

    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long =
        write { store.saveRun(runId, status, state, expectedVersion) }

    override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
        write { store.startStep(runId, step, intent, expectedVersion) }

    override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
        write { store.completeStep(runId, step, result, expectedVersion) }

    override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long =
        write { store.failStep(runId, step, error, expectedVersion) }
}
