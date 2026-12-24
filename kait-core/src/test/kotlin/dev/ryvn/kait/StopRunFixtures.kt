@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.resumeWithException
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Serializable
internal data class Errand(val item: String)

/** Whose turns the desk runs. */
internal val deskOwner = TurnOwner("alice", "acme")

/** [inner] as a worker sees it, with everything it implements; [before] runs before each change the worker asks for lands. */
internal class ChangingStore(val inner: InMemoryExecutionStore = InMemoryExecutionStore()) {
    /** The changes asked for so far, by the name of the call, and the kind of an event. */
    val changes = CopyOnWriteArrayList<String>()

    @Volatile
    var before: suspend (number: Int, change: String) -> Unit = { _, _ -> }

    val store: ExecutionStore = Proxy.newProxyInstance(
        javaClass.classLoader, arrayOf(RunStops::class.java, RunLeases::class.java, RunRecords::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            in CHANGES -> {
                changes += if (method.name != "appendRunEvent") method.name
                else args.filterIsInstance<JsonObject>().single().getValue("kind").jsonPrimitive.content
                runBlocking { before(changes.size, changes.last()) }
            }
            "equals" -> return@newProxyInstance proxy === args[0]
            "hashCode" -> return@newProxyInstance System.identityHashCode(proxy)
        }
        try {
            method.invoke(inner, *args.orEmpty())
        } catch (e: InvocationTargetException) {
            // A proxy wraps a checked exception that it throws, so the caller is resumed with it.
            @Suppress("UNCHECKED_CAST")
            (args.last() as Continuation<Any?>).intercepted().resumeWithException(e.targetException)
            COROUTINE_SUSPENDED
        }
    } as ExecutionStore

    private companion object {
        val CHANGES = setOf("saveRun", "startStep", "completeStep", "failStep", "requestApproval", "appendRunEvent")
    }
}

/**
 * An agent that is asked for five calls in two model steps, reads and writes among each other, and then answers. Agents built
 * over one desk are those of restarted processes.
 */
internal class ErrandDesk {
    /** The items whose handlers ran, in order. */
    val ran = CopyOnWriteArrayList<String>()

    /** The calls the model asked for, as `item` at its step, in order. */
    val asked = CopyOnWriteArrayList<Pair<StepKey, String>>()

    /** The requests the model got. */
    val requests = CopyOnWriteArrayList<ModelRequest>()

    /** Runs in the handler of an item before it counts as run. */
    @Volatile
    var during: suspend (item: String) -> Unit = {}

    private fun call(name: String, item: String) = ToolCall("call-$item", name, buildJsonObject { put("item", item) })

    fun agent(
        store: ExecutionStore,
        needsPerson: Set<String> = emptySet(),
        configure: AgentBuilder<Unit>.() -> Unit = {},
    ): Agent<Unit> = createAgent {
        model = FakeModel { request ->
            requests += request
            val calls = when (request.messages.count { it is Message.ToolOutput }) {
                0 -> listOf(call("look", "a"), call("write", "b"), call("write", "c"))
                3 -> listOf(call("write", "d"), call("look", "e"))
                else -> emptyList()
            }
            val step = request.messages.count { it is Message.Assistant }
            asked += calls.mapIndexed { index, call -> StepKey("tool-call:$step:$index", 0) to call.id.removePrefix("call-") }
            ModelResponse(
                Message.Assistant(if (calls.isEmpty()) "done" else "", calls), Usage(1, 1),
                if (calls.isEmpty()) FinishReason.Stop else FinishReason.ToolCalls,
            )
        }
        executionStore = store
        maxRetries = 0
        configure()
        tools {
            readTool<Errand>("look", "Look at an item") { errand ->
                during(errand.item)
                ran += errand.item
                "saw ${errand.item}"
            }
            writeTool<Errand>(
                "write", "Write an item",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { errand, _ -> "write:${errand.item}" },
                approval = if (needsPerson.isEmpty()) null else requireApproval(
                    principal = { _, _ -> "alice" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                    approvers = { _, decidedBy -> decidedBy != "alice" },
                    expiresIn = 30.minutes,
                    onlyWhen = { errand, _ -> errand.item in needsPerson },
                ),
            ) { errand, _, _ ->
                during(errand.item)
                ran += errand.item
                "wrote ${errand.item}"
            }
        }
    }

    fun stepOf(item: String): StepKey = asked.first { it.second == item }.first

    fun wrote(): List<String> = ran.filter { it in WRITES }

    companion object {
        val WRITES = setOf("b", "c", "d")
        val ALL = listOf("a", "b", "c", "d", "e")
    }
}

/** The items of [calls], by the keys the desk's writes are sent with. */
internal fun itemsOf(calls: List<RunToolCall>): List<String> = calls.map { it.idempotencyKey!!.removePrefix("write:") }

/** What the record is told between the look for a request to stop and the handler or model attempt it lets begin. */
private val BEGINNING = setOf("tool.proposed", "tool.moved", "model.started", "attempt.started", "config.used")

/**
 * Asserts that at most the one thing that was beginning went on after a stop that landed before [change]: of the [handlers] and
 * model [requests] that came after it, a read or model attempt that was let through, or a write whose start was recorded. The
 * turn is saved between the look and the model attempt.
 */
internal fun assertNothingNewBegan(handlers: Int, requests: Int, change: String, at: Int) = assertTrue(
    handlers + requests == 0 || handlers + requests == 1 && (change in BEGINNING || requests == 1 && change == "saveRun"),
    "$handlers handlers and $requests model requests began after the stop before change $at ($change)",
)

/** The events in the record of run [runId]. */
internal suspend fun RunRecords.eventsOf(runId: String): List<JsonObject> =
    runRecord(runId).getValue("events").jsonArray.map { it.jsonObject }

/** The names of [events], in order. */
internal fun kindsOf(events: List<JsonObject>): List<String> = events.map { it.getValue("kind").jsonPrimitive.content }
