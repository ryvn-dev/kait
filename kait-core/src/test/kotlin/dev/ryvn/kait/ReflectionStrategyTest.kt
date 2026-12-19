package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Serializable
data class Critique(val approved: Boolean, val feedback: String)

class ReflectionStrategyTest {

    private suspend fun reflect(
        writer: Agent<Caller>,
        critic: Agent<Caller>,
        publisher: Agent<Caller>,
        topic: String,
        caller: Caller,
        maxRounds: Int = 3,
    ): Pair<String, Usage> {
        var draft = writer.invoke("Draft: $topic", caller)
        var usage = draft.usage
        repeat(maxRounds) {
            val critique = critic.invoke<Critique>("Critique: ${draft.text}", caller)
            if (critique.approved) {
                val published = publisher.invoke("Publish: ${draft.text}", caller)
                return published.text to usage + published.usage
            }
            draft = writer.invoke("Revise: ${draft.text}. Feedback: ${critique.feedback}", caller)
            usage += draft.usage
        }
        return draft.text to usage
    }

    private fun agent(model: FakeModel, published: MutableList<String>? = null): Agent<Caller> =
        createAgent<Caller> {
            this.model = model
            if (published != null) {
                tools {
                    writeTool<OrderInput>(
                        "publish",
                        "Publish the draft",
                        allow = { _, caller ->
                            if (caller.canOrder) ToolDecision.Allow
                            else ToolDecision.Deny("caller may not publish")
                        },
                    ) { input -> published += input.item; "published ${input.item}" }
                }
            }
        }

    @Test
    fun `critique revise loop publishes only after approval`() = runTest {
        val published = mutableListOf<String>()
        val writer = agent(FakeModel.scripted("draft one", "draft two"))
        val critic = agent(
            FakeModel.scripted(
                """{"approved":false,"feedback":"too vague"}""",
                """{"approved":true,"feedback":""}""",
            ),
        )
        val publisher = agent(
            FakeModel.ofSteps(
                FakeStep.toolCall("publish", buildJsonObject { put("item", "draft two") }),
                FakeStep.reply("published draft two"),
            ),
            published,
        )
        val (answer, usage) = reflect(writer, critic, publisher, "restock note", Caller(true))
        assertEquals("published draft two", answer)
        assertEquals(listOf("draft two"), published)
        assertEquals(Usage(40, 20), usage)
    }

    @Test
    fun `unapproved draft never reaches the write tool`() = runTest {
        val published = mutableListOf<String>()
        val writer = agent(FakeModel.scripted("draft one", "draft two", "draft three"))
        val critic = agent(
            FakeModel.scripted(
                """{"approved":false,"feedback":"no"}""",
                """{"approved":false,"feedback":"still no"}""",
            ),
        )
        val publisher = agent(FakeModel.scripted("unreachable"), published)
        val (answer, _) = reflect(writer, critic, publisher, "note", Caller(true), maxRounds = 2)
        assertEquals("draft three", answer)
        assertTrue(published.isEmpty())
    }

    @Test
    fun `denied publish executes zero times`() = runTest {
        val published = mutableListOf<String>()
        val writer = agent(FakeModel.scripted("draft one"))
        val critic = agent(FakeModel.scripted("""{"approved":true,"feedback":""}"""))
        val publisher = agent(
            FakeModel.ofSteps(
                FakeStep.toolCall("publish", buildJsonObject { put("item", "draft one") }),
                FakeStep.reply("cannot publish"),
            ),
            published,
        )
        val (answer, _) = reflect(writer, critic, publisher, "note", Caller(false))
        assertEquals("cannot publish", answer)
        assertTrue(published.isEmpty())
    }

    @Test
    fun `cancelling the strategy cancels the running tool`() = runTest {
        val started = CompletableDeferred<Unit>()
        var completed = false
        val writer = agent(FakeModel.scripted("draft one"))
        val critic = agent(FakeModel.scripted("""{"approved":true,"feedback":""}"""))
        val publisher = createAgent<Caller> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("publish", buildJsonObject { put("item", "draft one") }),
                FakeStep.reply("unreachable"),
            )
            tools {
                writeTool<OrderInput>(
                    "publish",
                    "Publish the draft",
                    allow = { _, _ -> ToolDecision.Allow },
                ) {
                    started.complete(Unit)
                    delay(10_000)
                    completed = true
                    "published"
                }
            }
        }
        val job = async { reflect(writer, critic, publisher, "note", Caller(true)) }
        started.await()
        job.cancel()
        assertFailsWith<CancellationException> { job.await() }
        assertFalse(completed)
    }
}
