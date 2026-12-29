@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.released

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentBuilder
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolApproval
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.Usage
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.middleware.AgentListener
import dev.ryvn.kait.middleware.ModelCallRecord
import dev.ryvn.kait.middleware.RunSummary
import dev.ryvn.kait.middleware.ToolCallRecord
import dev.ryvn.kait.middleware.listenerMiddleware
import dev.ryvn.kait.runScope
import dev.ryvn.kait.test.FakeModel
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.days

/** What a turn is asked to do. The turns of an agent with a child agent run under a lease, so [delegated] ones do. */
enum class Errand(val delegated: Boolean = false) {
    /** One write no person is asked about. */
    Note,

    /** Two such writes in one step. */
    Notes,

    /** One write a person approves. */
    Payment,

    /** A read, a write too small to ask about, and two writes a person approves, all in one step. */
    Payments,

    /** Two payments too small to ask about alone, and once both are done a third. */
    Installments,

    /** A read and a write a person approves, which are all the calls the turn may make, and once both are done one more. */
    Capped,

    /** [Note], done by a child agent. */
    DelegatedNote(delegated = true),

    /** [Payment], done by a child agent. */
    DelegatedPayment(delegated = true),

    /** [Installments], done by a child agent. */
    DelegatedInstallments(delegated = true),
    ;

    fun message(runId: String): String = "$name $runId"
}

@Serializable
internal class Entry(val run: String, val item: String)

@Serializable
internal class Price(val run: String, val item: String, val amount: Int)

/** Where a worker stops for good, as [at] names it; reaching it calls [reached], and then the thread never goes on. */
class Stops(private val at: () -> String?, private val reached: (String) -> Unit) {
    fun pass(place: String) {
        if (place != at()) return
        reached(place)
        while (true) Thread.sleep(Long.MAX_VALUE)
    }
}

/**
 * The agents every worker builds, over [store] and [conversations]. The model answers from the messages alone, so any
 * worker continues a turn another one left; a tool's arguments name the root run, so its writes are counted there.
 */
open class Desk(
    protected val store: RunLeases,
    private val conversations: ConversationStore,
    private val outside: Outside,
    private val worker: String,
    private val stops: Stops,
) {
    private val modelCalls = AtomicInteger()

    val owner: TurnOwner = TurnOwner(principal = PRINCIPAL, tenant = TENANT)

    fun agentFor(errand: Errand): Agent<String> = when {
        errand.delegated -> delegating()
        errand == Errand.Capped -> working {
            keepsHistory()
            middleware { use(toolCallLimitMiddleware(2)) }
        }
        else -> working { keepsHistory() }
    }

    /**
     * Does [what] with run [runId]: an "approvedNote" is a note a person approves in a run scope, whose state is the
     * application's own, so that either version opens it. A desk of a later version knows more.
     */
    open suspend fun does(what: String, runId: String): JsonObject {
        if (what != "approvedNote") error("Unknown command '$what'.")
        val call = working {}.runScope(store, runId, PRINCIPAL) {
            callAfterApproval(
                "note", 1, "note", entry("note", runId, "b").arguments, PRINCIPAL, TENANT, "note@1", Instant.now().plusSeconds(3_600),
            )
        }
        return buildJsonObject {
            when (call) {
                is ApprovalCall.Waiting -> put("approvalId", call.approval.approvalId)
                is ApprovalCall.Done -> put("text", call.result.text)
                else -> error("Run '$runId' did not end its note: $call")
            }
        }
    }

    private fun delegating(): Agent<String> = createAgent<String> {
        basics()
        keepsHistory()
        childAgent("desk", working {}, "Does one errand") { _, _ -> ToolDecision.Allow }
    }

    private fun working(configure: AgentBuilder<String>.() -> Unit): Agent<String> = createAgent<String> {
        basics()
        configure()
        tools {
            readTool<Entry>("quote", "Look up the price of an item") { entry -> "quote ${entry.item} 900" }
            noteTool()
            payTool()
        }
    }

    internal open fun ToolsBuilder<String>.payTool() {
        writeTool<Price>(
            "pay", "Pay for an item",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { price, _ -> "pay:${price.run}:${price.item}" },
            approval = approvalOfPayments(),
        ) { price, _, key -> write("paid", price.run, price.item, key) }
    }

    internal open fun ToolsBuilder<String>.noteTool() {
        writeTool<Entry>(
            "note", "Write a note",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { entry, _ -> "note:${entry.run}:${entry.item}" },
        ) { entry, _, key -> write("noted", entry.run, entry.item, key) }
    }

    internal open fun ToolsBuilder<String>.approvalOfPayments(): ToolApproval<Price, String> = requireApproval(
        principal = { _, principal -> principal },
        tenant = { _, _ -> TENANT },
        domainVersion = { price, _ -> "price@${price.amount}" },
        approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
        expiresIn = APPROVAL_LIFE,
        onlyWhen = { price, _ -> price.amount > SMALL },
    )

    private fun AgentBuilder<String>.basics() {
        model = model()
        maxRetries = 0
        executionStore = store
        middleware {
            use(listenerMiddleware(Hearing(outside, worker)))
            afterAgent { state -> state.also { stops.pass("answer accepted") } }
        }
    }

    private fun AgentBuilder<String>.keepsHistory() {
        checkpointer = ConversationStoreCheckpointer(conversations)
    }

    internal fun write(done: String, runId: String, item: String, key: String): String {
        stops.pass("before $item")
        outside.arrive(runId, worker, key)
        stops.pass("after $item")
        return "$done $item"
    }

    private fun model(): ChatModel = FakeModel { request ->
        stops.pass("model ${modelCalls.incrementAndGet()}")
        val (errand, runId) = request.messages.filterIsInstance<Message.User>().last().text.split(' ')
        val outputs = request.messages.takeLastWhile { it !is Message.User }.filterIsInstance<Message.ToolOutput>()
        val calls = if (outputs.isEmpty()) callsOf(Errand.valueOf(errand), runId) else laterCallsOf(Errand.valueOf(errand), runId, outputs.size)
        if (calls.isEmpty()) {
            ModelResponse(Message.Assistant("done: ${outputs.joinToString("; ") { it.text }}"), Usage(10, 1))
        } else {
            ModelResponse(Message.Assistant("", calls), Usage(10, 1), FinishReason.ToolCalls)
        }
    }

    private fun callsOf(errand: Errand, runId: String): List<ToolCall> = when (errand) {
        Errand.Note -> listOf(entry("note", runId, "a"))
        Errand.Notes -> listOf(entry("note", runId, "a"), entry("note", runId, "b"))
        Errand.Payment -> listOf(price(runId, "a", 900))
        Errand.Payments -> listOf(entry("quote", runId, "a"), price(runId, "small", 5), price(runId, "a", 900), price(runId, "b", 700))
        Errand.Installments -> listOf(price(runId, "a", 60), price(runId, "b", 60))
        Errand.Capped -> listOf(entry("quote", runId, "a"), price(runId, "a", 900))
        Errand.DelegatedNote -> listOf(delegation(Errand.Note, runId))
        Errand.DelegatedPayment -> listOf(delegation(Errand.Payment, runId))
        Errand.DelegatedInstallments -> listOf(delegation(Errand.Installments, runId))
    }

    /** What the model asks for once [done] calls of [errand] are answered. */
    private fun laterCallsOf(errand: Errand, runId: String, done: Int): List<ToolCall> = when {
        errand == Errand.Installments && done == 2 -> listOf(price(runId, "c", 60))
        errand == Errand.Capped && done == 2 -> listOf(entry("note", runId, "b"))
        else -> emptyList()
    }

    private fun entry(tool: String, runId: String, item: String) =
        ToolCall("$tool-$item", tool, buildJsonObject { put("run", runId); put("item", item) })

    private fun price(runId: String, item: String, amount: Int) =
        ToolCall("pay-$item", "pay", buildJsonObject { put("run", runId); put("item", item); put("amount", amount) })

    private fun delegation(errand: Errand, runId: String) =
        ToolCall("desk-1", "desk", buildJsonObject { put("message", errand.message(runId)) })

    companion object {
        const val PRINCIPAL: String = "alice"
        const val TENANT: String = "acme"
        internal const val SMALL = 100

        /** Longer than any stored file is kept, so its approvals can still be decided whenever a test reads it. */
        internal val APPROVAL_LIFE = 36_500.days
    }
}

/** Writes down what a listener is told, under the id of the run it is told of. */
private class Hearing(private val outside: Outside, private val worker: String) : AgentListener<String> {
    override suspend fun onModelCall(call: ModelCallRecord, context: String) = outside.hear(call.runId, worker, "model ${call.step}")

    override suspend fun onToolCall(call: ToolCallRecord, context: String) =
        outside.hear(call.runId, worker, "${call.toolCallId} ${call.outcome}")

    override suspend fun onRunEnd(run: RunSummary, context: String) = outside.hear(run.runId, worker, "end ${run.end::class.simpleName}")
}

/** [store] for a process that stops for good right after a save or the end of a step, counted from 1. */
internal class StoppingStore(private val store: RunLeases, private val stops: Stops) : RunRecords by (store as RunRecords), RunLeases {
    private val saves = AtomicInteger()
    private val ends = AtomicInteger()

    override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = store.withRunLease(runId, block)

    override suspend fun checkRunLease(runId: String) = store.checkRunLease(runId)

    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long =
        store.saveRun(runId, status, state, expectedVersion).also {
            stops.pass("saved ${saves.incrementAndGet()}")
            stops.pass("saved ${(state as? JsonObject)?.get("phase").toString().trim('"')}")
        }

    override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
        store.completeStep(runId, step, result, expectedVersion).also { stops.pass("step ended ${ends.incrementAndGet()}") }
}

/** [store] for a process that stops for good right before or right after a conversation is saved. */
internal class StoppingConversations(private val store: ConversationStore, private val stops: Stops) : ConversationStore {
    override suspend fun load(conversationId: String): VersionedConversation = store.load(conversationId)

    override suspend fun save(conversationId: String, messages: List<Message>, expectedVersion: Long): Long {
        stops.pass("conversation unsaved")
        return store.save(conversationId, messages, expectedVersion).also { stops.pass("conversation saved") }
    }
}
