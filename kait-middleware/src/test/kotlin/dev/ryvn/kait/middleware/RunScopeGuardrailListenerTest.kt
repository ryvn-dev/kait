@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.GuardrailStage
import dev.ryvn.kait.GuardrailTripwireException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.runScope
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class RunScopeGuardrailListenerTest {
    private fun asking(vararg messages: Message) = ModelPortRequest(messages.toList())

    @Test
    fun `in a run scope the input guardrail checks the latest user message of each port call once per text, and an invoke only before the run`() = runTest {
        val checked = CopyOnWriteArrayList<String>()
        val fake = FakeModel.scripted("ok", "ok")
        val agent = createAgent {
            model = fake
            middleware {
                use(
                    inputGuardrailMiddleware("no-secrets") { text ->
                        checked += text
                        if ("password" in text) GuardrailResult.Tripwire("contains password") else GuardrailResult.Pass
                    },
                )
            }
        }
        agent.runScope {
            model.complete(asking(Message.User("draft it")))
            model.complete(asking(Message.User("draft it"), Message.Assistant("ok"), Message.User("draft it")))
            val blocked = assertFailsWith<GuardrailTripwireException> {
                model.complete(asking(Message.User("my password is hunter2")))
            }
            assertEquals("KAIT-E112", blocked.code)
            assertEquals(GuardrailStage.Input, blocked.stage)
        }
        assertEquals(listOf("draft it", "my password is hunter2"), checked)
        assertEquals(2, fake.requests.size)

        checked.clear()
        val loop = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.ToolCallStep(name = "lookup", arguments = buildJsonObject { put("city", "A") }),
                FakeStep.reply("Done."),
            )
            tools { readTool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware {
                use(inputGuardrailMiddleware("input") { text -> checked += text; GuardrailResult.Pass })
            }
        }
        loop.invoke("weather?")
        assertEquals(listOf("weather?"), checked)
    }

    @Test
    fun `a listener sees a run scope start and end under the scope's run id, with its steps and usage`() = runTest {
        val starts = CopyOnWriteArrayList<String>()
        val calls = CopyOnWriteArrayList<ModelCallRecord>()
        val ends = CopyOnWriteArrayList<RunSummary>()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.Reply("a", usage = Usage(3, 1)),
                FakeStep.Reply("b", usage = Usage(5, 2)),
            )
            middleware {
                use(
                    listenerMiddleware(
                        object : AgentListener<Unit> {
                            override suspend fun onRunStart(context: Unit) {
                                starts += "start"
                            }

                            override suspend fun onModelCall(call: ModelCallRecord, context: Unit) {
                                calls += call
                            }

                            override suspend fun onRunEnd(run: RunSummary, context: Unit) {
                                ends += run
                            }
                        },
                    ),
                )
            }
        }
        var root = ""
        var child = ""
        agent.runScope {
            root = runId
            model.complete(asking(Message.User("a")))
            childScope {
                child = runId
                model.complete(asking(Message.User("b")))
            }
        }
        assertEquals(listOf("start", "start"), starts)
        assertEquals(listOf(root, child), calls.map { it.runId })
        assertEquals(listOf(child, root), ends.map { it.runId })
        assertEquals(listOf(2, 2), ends.map { it.steps })
        assertEquals(listOf(Usage(8, 3), Usage(8, 3)), ends.map { it.usage })
        val end = assertIs<RunEnd.Completed>(ends.last().end).result
        assertEquals(FinishReason.Stop, end.finishReason)
        assertEquals(root, end.runId)

        val failing = CopyOnWriteArrayList<RunSummary>()
        val broken = createAgent {
            model = FakeModel.scripted()
            middleware {
                use(
                    listenerMiddleware(
                        object : AgentListener<Unit> {
                            override suspend fun onRunEnd(run: RunSummary, context: Unit) {
                                failing += run
                            }
                        },
                    ),
                )
            }
        }
        val error = assertFailsWith<IllegalStateException> { broken.runScope { error("boom") } }
        val seen = assertIs<IllegalStateException>(assertIs<RunEnd.Failed>(failing.single().end).error)
        assertEquals(error.message, seen.message)
    }
}
