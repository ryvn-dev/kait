@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.toolWrites
import dev.ryvn.kait.decide
import dev.ryvn.kait.runScope
import dev.ryvn.kait.strategies.readChildren
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.hours

/** The system outside Kait that the plan writes to: it can be asked what it holds under an idempotency key. */
internal interface Shop {
    suspend fun write(key: String): String

    suspend fun find(key: String): String?
}

@Serializable
internal class Topic(val topic: String)

@Serializable
internal class Item(val item: String)

/**
 * The application of acceptance scenario 13, the way a user writes it: an agent makes a plan, three researchers read side
 * by side, a person approves the first write, and two writes go to a [shop]. Everything it knows is in [store], so a new
 * process makes a new one of these and calls [approveAndFinish] again. The models are scripted; no key is needed.
 */
internal class PlanThatWrites(
    private val store: ExecutionStore,
    private val shop: Shop,
    private val planId: String = "office",
    private val catalogue: suspend (topic: String) -> String = { "$it: fine" },
) {
    private val owner = TurnOwner(principal = "ann", tenant = "acme")

    private val planner: SimpleAgent = createAgent {
        model = FakeModel.byPrompt(GOAL to listOf(FakeStep.reply("$ORDER\n$TELL")))
    }

    private val researcher: SimpleAgent = createAgent {
        model = FakeModel.byPrompt(
            *topics.map { it to listOf(FakeStep.toolCall("look_up", """{"topic":"$it"}"""), FakeStep.reply("$it: fine")) }.toTypedArray(),
        )
        tools { readTool<Topic>("look_up", "Looks a topic up in the catalogue.") { catalogue(it.topic) } }
    }

    private val buyer: SimpleAgent = createAgent {
        model = FakeModel { request ->
            val (tool, item) = if (request.messages.filterIsInstance<Message.User>().any { ORDER in it.text }) "order" to "desks" else "tell" to "team"
            writeUntilDone(request, tool, item)
        }
        executionStore = store
        tools {
            writeTool<Item>(
                "order", "Orders an item.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { it, _ -> "order:${it.item}" },
                approval = requireApproval(
                    principal = { _, _ -> "ann" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                    approvers = { _, by -> by == "manager" }, expiresIn = 1.hours,
                ),
            ) { _, _, key -> shop.write(key) }
            writeTool<Item>("tell", "Tells someone.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { it, _ -> "tell:${it.item}" }) { _, _, key ->
                shop.write(key)
            }
        }
    }

    /**
     * The scripted model of a step with one write: it calls [tool] and answers. It calls it again only when it reads that
     * the shop never got the call, and not when it reads that nobody knows, as the result tells it.
     */
    private fun writeUntilDone(request: ModelRequest, tool: String, item: String): ModelResponse {
        val results = request.messages.filterIsInstance<Message.ToolOutput>()
        if (results.isNotEmpty() && NEVER_ARRIVED !in results.last().text) {
            return ModelResponse(Message.Assistant(if (results.last().isError) "Nobody knows." else "Done."), Usage(10, 5), FinishReason.Stop)
        }
        val call = ToolCall("call_${results.size + 1}", tool, buildJsonObject { put("item", item) })
        return ModelResponse(Message.Assistant("", listOf(call)), Usage(10, 5), FinishReason.ToolCalls)
    }

    /** Goes on with the plan from where its stored steps end: the turn that waits for a person, or null when the plan ended. */
    private suspend fun enter(): Turn? {
        if (store.loadRun(planId)?.run?.status == RunStatus.Finished) return null
        val waiting = buyer.runScope(store, planId) {
            val steps = readStep<List<String>>("plan", 1, boundTo = GOAL) { planner.invoke(GOAL).text.lines() }
            val found = readChildren<String>(
                "research", 1, boundTo = GOAL,
                *topics.map { topic -> topic to suspend { researcher.invoke("Look up $topic").text } }.toTypedArray(),
            )
            for ((index, step) in steps.withIndex()) {
                val turn = turnStep("step-$index", 1, "$step\n${found.values.joinToString("\n")}", owner)
                if (turn !is Turn.Completed) return@runScope turn
            }
            null
        }
        if (waiting == null) store.finishRun(planId)
        return waiting
    }

    /**
     * [enter], after it settled the writes an earlier process left without an outcome. Kait calls a write unknown only when
     * its lease is over; one that this process sent itself is left to the next one, as the shop may still be at work on it.
     */
    suspend fun goOn(): Turn? {
        while (true) {
            try {
                return enter()
            } catch (e: ExecutionConflictException) {
                if (e.reason != ExecutionConflictReason.StepOutcomeUnknown || e.startedHere) throw e
                settle(e.runId, checkNotNull(e.step))
            }
        }
    }

    /** Records what the shop says of write [step] of the turn in run [runId]. When it never arrived, the turn's model reads so and calls again. */
    private suspend fun settle(runId: String, step: StepKey) {
        (store as RunLeases).withRunLease(runId) {
            val key = checkNotNull(checkNotNull(store.loadRun(runId)).toolWrites().single { it.step == step }.idempotencyKey)
            val found = shop.find(key)
            if (found != null) store.reconcileCompleted(runId, step, found) else store.reconcileFailed(runId, step, NEVER_ARRIVED)
        }
    }

    /** Runs the plan to its end, the manager approving what it waits for. */
    suspend fun approveAndFinish() {
        while (true) {
            val waiting = goOn() as Turn.AwaitingApproval? ?: return
            buyer.decide(waiting.runId, owner, *waiting.approvals.map { ApprovalDecision.approve(it.approvalId, by = "manager") }.toTypedArray())
        }
    }

    companion object {
        const val GOAL: String = "Set the office up"
        private const val ORDER = "Order 4 desks"
        private const val TELL = "Tell the team"
        private const val NEVER_ARRIVED = "The shop never got this call."
        val topics: List<String> = listOf("prices", "stock", "delivery")

        /** What the shop has once the plan ended, each written once, in this order. */
        val writes: List<String> = listOf("order:desks", "tell:team")
    }
}
