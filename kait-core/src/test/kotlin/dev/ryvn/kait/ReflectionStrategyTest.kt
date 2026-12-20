package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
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
private data class ReflectionOrderInput(val item: String)

private data class ReflectionCaller(val canPublish: Boolean)

class ReflectionStrategyTest {

    private fun agent(model: FakeModel, published: MutableList<String>? = null): Agent<ReflectionCaller> =
        createAgent<ReflectionCaller> {
            this.model = model
            if (published != null) {
                tools {
                    writeTool<ReflectionOrderInput>(
                        "publish",
                        "Publish the draft",
                        allow = { _, caller ->
                            if (caller.canPublish) ToolDecision.Allow
                            else ToolDecision.Deny("caller may not publish")
                        },
                        idempotencyKey = RepeatIsNewWrite,
                    ) { input, _, _ -> published += input.item; "published ${input.item}" }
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
        val (answer, usage) = reflectionStrategy(writer, critic, publisher, "restock note", ReflectionCaller(true))
        assertEquals("published draft two", answer)
        assertEquals(listOf("draft two"), published)
        assertEquals(Usage(60, 30), usage)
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
        val publisherModel = FakeModel.scripted("unreachable")
        val publisher = agent(publisherModel, published)
        val (answer, _) = reflectionStrategy(writer, critic, publisher, "note", ReflectionCaller(true), maxRounds = 2)
        assertEquals("draft three", answer)
        assertTrue(published.isEmpty())
        assertTrue(publisherModel.requests.isEmpty())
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
        val (answer, _) = reflectionStrategy(writer, critic, publisher, "note", ReflectionCaller(false))
        assertEquals("cannot publish", answer)
        assertTrue(published.isEmpty())
    }

    @Test
    fun `cancelling the strategy cancels the running tool`() = runTest {
        val started = CompletableDeferred<Unit>()
        var completed = false
        val writer = agent(FakeModel.scripted("draft one"))
        val critic = agent(FakeModel.scripted("""{"approved":true,"feedback":""}"""))
        val publisher = createAgent<ReflectionCaller> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("publish", buildJsonObject { put("item", "draft one") }),
                FakeStep.reply("unreachable"),
            )
            tools {
                writeTool<ReflectionOrderInput>(
                    "publish",
                    "Publish the draft",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ ->
                    started.complete(Unit)
                    delay(10_000)
                    completed = true
                    "published"
                }
            }
        }
        val job = async { reflectionStrategy(writer, critic, publisher, "note", ReflectionCaller(true)) }
        started.await()
        job.cancel()
        assertFailsWith<CancellationException> { job.await() }
        assertFalse(completed)
    }
}
