@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What a fan-out written by hand in a run scope does today: three agents are asked at once and the first two answers
 * are kept. Nothing stores which two won, and a branch may write.
 */
class HandWrittenFanOutTest {
    @Serializable
    class Query(val q: String)

    private class ProcessStopped : RuntimeException("the process stops here")

    private val store = InMemoryExecutionStore()
    private val writes = CopyOnWriteArrayList<String>()
    private val models = mutableMapOf<String, FakeModel>()

    private fun expert(name: String, lookup: suspend () -> Unit): SimpleAgent = createAgent {
        model = scripted(name)
        tools { readTool<Query>("lookup", "Looks up the rates.") { _ -> lookup(); "found" } }
    }

    private fun writingExpert(name: String, lookup: suspend () -> Unit): SimpleAgent = createAgent {
        model = scripted(name)
        tools {
            writeTool<Query>(
                "lookup", "Looks up the rates and logs the query.",
                allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { query, _ -> "log:$name:${query.q}" },
            ) { _, _, key ->
                writes += key
                lookup()
                "found"
            }
        }
    }

    private fun scripted(name: String): FakeModel =
        FakeModel.byRound(FakeStep.toolCall("lookup", buildJsonObject { put("q", "rates") }), FakeStep.reply("answer of $name"))
            .also { models[name] = it }

    private suspend fun research(experts: List<SimpleAgent>, stopAfterJoin: Boolean = false): String =
        createAgent { model = FakeModel.scripted("unused") }.runScope(store, "research-1") {
            val firstTwo = channelFlow { experts.forEach { expert -> launch { send(expert.invoke("What are the rates?").text) } } }
                .take(2).toList()
            if (stopAfterJoin) throw ProcessStopped()
            durableStep<String>("file-report", 1, boundTo = firstTwo.sorted().joinToString()) { "filed: ${firstTwo.sorted()}" }
        }

    @Test
    fun `current behaviour - a hand-written first two of three picks other winners on a second entry and the bound step refuses`() = runBlocking {
        val never = CompletableDeferred<Unit>()
        var slow = "c"
        val experts = listOf("a", "b", "c").map { name -> expert(name) { if (name == slow) never.await() } }

        assertEquals("filed: [answer of a, answer of b]", research(experts))
        slow = "a"
        val refused = assertFailsWith<KaitConfigurationException> { research(experts) }

        assertEquals("KAIT-E133", refused.code)
        assertEquals(mapOf("a" to 3, "b" to 4, "c" to 3), models.mapValues { it.value.requests.size }, "every agent was asked again")
    }

    @Test
    fun `current behaviour - a hand-written loser that writes is cancelled in its write and writes again on the next entry`() = runBlocking {
        val never = CompletableDeferred<Unit>()
        var writeStarted = CompletableDeferred<Unit>()
        val experts = listOf(
            expert("a") { writeStarted.await() },
            expert("b") { writeStarted.await() },
            writingExpert("c") { writeStarted.complete(Unit); never.await() },
        )

        assertFailsWith<ProcessStopped> { research(experts, stopAfterJoin = true) }
        assertEquals(listOf("log:c:rates"), writes.toList(), "the loser's write had started when it was cancelled")
        writeStarted = CompletableDeferred()
        assertEquals("filed: [answer of a, answer of b]", research(experts))

        assertEquals(listOf("log:c:rates", "log:c:rates"), writes.toList(), "the same write was made a second time")
        val summary = store.runRecord("research-1").jsonObject.getValue("summary").jsonObject
        assertEquals("done", summary.getValue("next").jsonPrimitive.content, "the record does not know of either write")
        assertEquals("[]", summary.getValue("uncertain").toString())
    }
}
