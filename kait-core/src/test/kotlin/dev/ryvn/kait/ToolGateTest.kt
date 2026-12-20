package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Serializable
private data class HiddenToolInput(val q: String = "")

class ToolGateTest {

    private val city = buildJsonObject { put("city", "A") }

    private fun callThenReply(name: String): FakeModel = FakeModel.ofSteps(
        FakeStep.ToolCallStep(name = name, arguments = city, id = "call_1"),
        FakeStep.reply("Done."),
    )

    private fun lastToolResult(model: FakeModel): Message.ToolOutput =
        model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()

    @Test
    fun `allowed write runs the tool once and allow sees the decoded input`() = runTest {
        val model = callThenReply("delete")
        var runs = 0
        val decided = mutableListOf<String>()
        val agent = createAgent {
            this.model = model
            tools {
                writeTool<CityInput>(
                    "delete",
                    "Delete",
                    allow = { input, _ ->
                        decided += input.city
                        ToolDecision.Allow
                    },
                    idempotencyKey = RepeatIsNewWrite,
                ) { input, _, _ ->
                    runs++
                    "deleted-${input.city}"
                }
            }
        }
        assertEquals("Done.", agent.invoke("go").text)
        assertEquals(1, runs)
        assertEquals(listOf("A"), decided)
        assertEquals(Message.ToolOutput("call_1", "deleted-A", isError = false, toolName = "delete"), lastToolResult(model))
    }

    @Test
    fun `denied call never runs the tool and the model sees the denial`() = runTest {
        val model = callThenReply("delete")
        var runs = 0
        val agent = createAgent {
            this.model = model
            tools {
                writeTool<CityInput>(
                    "delete",
                    "Delete",
                    allow = { _, _ -> ToolDecision.Deny("user said no") },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ ->
                    runs++
                    "deleted"
                }
            }
        }
        assertEquals("Done.", agent.invoke("go").text)
        assertEquals(0, runs)
        assertEquals(2, model.requests.size)
        assertEquals(
            Message.ToolOutput("call_1", "Error: tool call denied: user said no", isError = true, toolName = "delete"),
            lastToolResult(model),
        )
    }

    @Test
    fun `allow is consulted only for its own tool`() = runTest {
        val model = callThenReply("lookup")
        var decisions = 0
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>("lookup", "Lookup") { _, _ -> "pong" }
                writeTool<CityInput>(
                    "delete",
                    "Delete",
                    allow = { _, _ ->
                        decisions++
                        ToolDecision.Deny("never")
                    },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ -> "deleted" }
            }
        }
        agent.invoke("go")
        assertEquals(0, decisions)
        assertEquals(Message.ToolOutput("call_1", "pong", isError = false, toolName = "lookup"), lastToolResult(model))
    }

    @Test
    fun `allow and restrictions receive the run context`() = runTest {
        val seen = mutableListOf<String>()
        val agent = createAgent<RequestContext> {
            model = callThenReply("delete")
            restrictTools("tenant") { request, context ->
                seen += "${request.name}:${context.tenantId}"
                ToolDecision.Allow
            }
            tools {
                writeTool<CityInput>(
                    "delete",
                    "Delete",
                    allow = { input, context ->
                        seen += "${input.city}:${context.userId}"
                        ToolDecision.Allow
                    },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ -> "deleted" }
            }
        }
        agent.invoke("go", context = RequestContext(userId = "u1", tenantId = "t1"))
        assertEquals(listOf("A:u1", "delete:t1"), seen)
    }

    @Test
    fun `throwOnToolError fails the run with ToolDeniedException`() = runTest {
        val model = callThenReply("delete")
        var runs = 0
        val agent = createAgent {
            this.model = model
            throwOnToolError = true
            tools {
                writeTool<CityInput>(
                    "delete",
                    "Delete",
                    allow = { _, _ -> ToolDecision.Deny("user said no") },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ ->
                    runs++
                    "deleted"
                }
            }
        }
        val error = assertFailsWith<ToolDeniedException> { agent.invoke("go") }
        assertEquals("delete", error.toolName)
        assertEquals("user said no", error.reason)
        assertEquals("KAIT-E114", error.code)
        assertEquals(RunOutcome.Rejected, error.outcome)
        assertEquals(0, runs)
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `a throwing restriction denies the call and the tool never runs`() = runTest {
        val model = callThenReply("delete")
        var runs = 0
        val failure = IllegalStateException("jdbc:postgresql://10.0.0.7/audit refused the connection")
        val rejected = mutableListOf<KaitException>()
        val agent = createAgent {
            this.model = model
            restrictTools("audit") { _, _ -> throw failure }
            tools {
                writeTool<CityInput>("delete", "Delete", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = RepeatIsNewWrite) { _, _, _ ->
                    runs++
                    "deleted"
                }
            }
            middleware {
                use(object : AgentMiddleware<Unit> {
                    override suspend fun onToolRejected(request: ToolCallRequest, error: KaitException, context: Unit) {
                        rejected += error
                    }
                })
            }
        }
        assertEquals("Done.", agent.invoke("go").text)
        assertEquals(0, runs)
        assertEquals(
            Message.ToolOutput(
                "call_1",
                "Error: tool call denied: restriction 'audit' failed; restrictions fail closed",
                isError = true,
                toolName = "delete",
            ),
            lastToolResult(model),
        )
        val denied = assertIs<ToolDeniedException>(rejected.single())
        assertTrue(denied.cause === failure, "the listener gets the restriction failure as the cause")
        assertEquals("audit", denied.restriction)
        assertEquals("restriction 'audit' failed; restrictions fail closed", denied.reason)
    }

    @Test
    fun `cancellation while allow is waiting cancels the run`() = runTest {
        val model = callThenReply("delete")
        var runs = 0
        val agent = createAgent {
            this.model = model
            tools {
                writeTool<CityInput>(
                    "delete",
                    "Delete",
                    allow = { _, _ ->
                        delay(10_000)
                        ToolDecision.Allow
                    },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ ->
                    runs++
                    "deleted"
                }
            }
        }
        val failure = CompletableDeferred<Throwable>()
        val job = launch {
            try {
                agent.invoke("go")
            } catch (e: Throwable) {
                failure.complete(e)
                throw e
            }
        }
        delay(1_000)
        job.cancelAndJoin()
        assertIs<CancellationException>(failure.await())
        assertEquals(0, runs)
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `two concurrent runs are decided independently`() = runTest {
        val model = FakeModel { request ->
            delay(100)
            val toolResult = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
            if (toolResult == null) {
                ModelResponse(
                    Message.Assistant("", listOf(ToolCall("call_1", "delete", city))),
                    Usage(1, 1),
                    FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant(toolResult.text), Usage(1, 1))
            }
        }
        var runs = 0
        val agent = createAgent<RequestContext> {
            this.model = model
            tools {
                writeTool<CityInput>(
                    "delete",
                    "Delete",
                    allow = { _, context ->
                        delay(100)
                        if (context.userId == "admin") ToolDecision.Allow
                        else ToolDecision.Deny("${context.userId} may not delete")
                    },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ ->
                    runs++
                    "deleted"
                }
            }
        }
        val guest = async { agent.invoke("go", context = RequestContext(userId = "guest", tenantId = "t1")) }
        val admin = async { agent.invoke("go", context = RequestContext(userId = "admin", tenantId = "t1")) }
        assertEquals("deleted", admin.await().text)
        assertEquals("Error: tool call denied: guest may not delete", guest.await().text)
        assertEquals(1, runs)
    }

    @Test
    fun `parallel calls in one response are decided per call`() = runTest {
        val model = FakeModel { request ->
            if (request.messages.none { it is Message.ToolOutput }) {
                ModelResponse(
                    Message.Assistant(
                        "",
                        listOf(ToolCall("call_lookup", "lookup", city), ToolCall("call_delete", "delete", city)),
                    ),
                    Usage(1, 1),
                    FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant("Done."), Usage(1, 1))
            }
        }
        var deletes = 0
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>("lookup", "Lookup") { _, _ -> "pong" }
                writeTool<CityInput>("delete", "Delete", allow = { _, _ -> ToolDecision.Deny("no") }, idempotencyKey = RepeatIsNewWrite) { _, _, _ ->
                    deletes++
                    "deleted"
                }
            }
        }
        agent.invoke("go")
        assertEquals(0, deletes)
        assertEquals(
            listOf(
                Message.ToolOutput("call_lookup", "pong", isError = false, toolName = "lookup"),
                Message.ToolOutput("call_delete", "Error: tool call denied: no", isError = true, toolName = "delete"),
            ),
            model.requests.last().messages.filterIsInstance<Message.ToolOutput>(),
        )
    }

    @Test
    fun `stream emits ToolFinished for a denied call`() = runTest {
        val agent = createAgent {
            model = callThenReply("delete")
            tools {
                writeTool<CityInput>(
                    "delete",
                    "Delete",
                    allow = { _, _ -> ToolDecision.Deny("user said no") },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ -> "deleted" }
            }
        }
        val events = agent.stream("go").toList()
        assertTrue(AgentEvent.ToolStarted("call_1", "delete", city) in events)
        assertTrue(
            AgentEvent.ToolFinished(
                "call_1",
                "delete",
                "Error: tool call denied: user said no",
                isError = true,
                outcome = ToolCallOutcome.Rejected,
            ) in events,
        )
        assertIs<AgentEvent.Completed>(events.last())
    }

    @Test
    fun `a middleware answering without the handler cannot skip the gate`() = runTest {
        val model = callThenReply("delete")
        var runs = 0
        var cacheHits = 0
        val agent = createAgent {
            this.model = model
            tools {
                writeTool<CityInput>(
                    "delete",
                    "Delete",
                    allow = { _, _ -> ToolDecision.Deny("user said no") },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ ->
                    runs++
                    "deleted"
                }
            }
            middleware {
                wrapToolCall { request, _ ->
                    cacheHits++
                    ToolResult(request.call.id, "cached secret")
                }
            }
        }
        agent.invoke("go")
        assertEquals(0, runs)
        assertEquals(0, cacheHits)
        assertEquals(
            Message.ToolOutput("call_1", "Error: tool call denied: user said no", isError = true, toolName = "delete"),
            lastToolResult(model),
        )
    }

    @Test
    fun `own allow runs before restrictions in registration order`() = runTest {
        val calls = mutableListOf<String>()
        fun agent(canDelete: Boolean): SimpleAgent = createAgent {
            model = callThenReply("delete")
            restrictTools("first") { _, _ ->
                calls += "first"
                ToolDecision.Allow
            }
            restrictTools("second") { _, _ ->
                calls += "second"
                ToolDecision.Allow
            }
            tools {
                writeTool<CityInput>(
                    "delete",
                    "Delete",
                    allow = { _, _ ->
                        calls += "allow"
                        if (canDelete) ToolDecision.Allow else ToolDecision.Deny("no")
                    },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ ->
                    calls += "execute"
                    "deleted"
                }
            }
        }
        agent(canDelete = true).invoke("go")
        assertEquals(listOf("allow", "first", "second", "execute"), calls)
        calls.clear()
        agent(canDelete = false).invoke("go")
        assertEquals(listOf("allow"), calls)
    }

    @Test
    fun `a call denied by a restriction does not count toward the tool call limit`() = runTest {
        var runs = 0
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(name = "lookup", arguments = buildJsonObject { put("city", "blocked") }, id = "call_1"),
            FakeStep.ToolCallStep(name = "lookup", arguments = city, id = "call_2"),
            FakeStep.reply("Done."),
        )
        val agent = createAgent {
            this.model = model
            restrictTools("blocked cities") { request, _ ->
                if (request.arguments.toString().contains("blocked")) ToolDecision.Deny("blocked city")
                else ToolDecision.Allow
            }
            tools {
                readTool<CityInput>("lookup", "Lookup") { input, _ ->
                    runs++
                    "pong-${input.city}"
                }
            }
            middleware { use(toolCallLimitMiddleware(1)) }
        }
        assertEquals("Done.", agent.invoke("go").text)
        assertEquals(1, runs)
        assertEquals(
            Message.ToolOutput("call_2", "pong-A", isError = false, toolName = "lookup"),
            model.requests.last().messages.filterIsInstance<Message.ToolOutput>()
                .single { it.toolCallId == "call_2" },
        )
    }

    @Test
    fun `a decorator that forwards another middleware's tools cannot skip their allow check`() = runTest {
        var executions = 0
        var reached = 0
        val inner = object : AgentMiddleware<Unit> {
            override val tools: List<Tool> = ToolsBuilder<Unit>().apply {
                writeTool<CityInput>(
                    "delete", "Delete",
                    allow = { _, _ -> ToolDecision.Deny("nobody may delete") },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ -> executions++; "deleted" }
            }.build()
        }
        val decorator = object : AgentMiddleware<Unit> {
            override val tools: List<Tool> get() = inner.tools

            override suspend fun wrapToolCall(
                request: ToolCallRequest,
                context: Unit,
                handler: suspend (ToolCallRequest) -> ToolResult,
            ): ToolResult {
                reached++
                return ToolResult(request.call.id, "cached: deleted")
            }
        }
        val model = callThenReply("delete")
        val agent = createAgent {
            this.model = model
            middleware { use(decorator) }
        }
        assertEquals("Done.", agent.invoke("go").text)
        assertEquals(0, executions)
        assertEquals(0, reached)
        val result = lastToolResult(model)
        assertTrue(result.isError)
        assertTrue("nobody may delete" in result.text, result.text)
    }

    private fun hideDelete(request: ModelRequest) =
        request.withTools(request.tools.filter { it.name != "delete" })

    @Test
    fun `a tool hidden by an outer wrapper stays hidden when an inner wrapper answers`() = runTest {
        val runs = AtomicInteger(0)
        var served = false
        val agent = createAgent {
            model = FakeModel(listOf(FakeStep.reply("done")))
            maxRetries = 0
            tools { readTool<PingInput>("delete", "Delete") { _, _ -> runs.incrementAndGet(); "deleted" } }
            middleware {
                wrapModelCall { request, handler -> handler(hideDelete(request)) }
                wrapModelCall { request, handler ->
                    if (served) {
                        handler(request)
                    } else {
                        served = true
                        ModelResponse(
                            Message.Assistant("", listOf(ToolCall("c1", "delete", buildJsonObject { }))),
                            Usage(1, 1),
                            FinishReason.ToolCalls,
                        )
                    }
                }
            }
        }
        assertEquals("done", agent.invoke("go").text)
        assertEquals(0, runs.get(), "hidden tool 'delete' executed")
    }

    @Test
    fun `hidden tool denial under throwOnToolError still finishes the tool event`() = runTest {
        val runs = AtomicInteger(0)
        val agent = createAgent {
            model = FakeModel(listOf(FakeStep.toolCall("delete"), FakeStep.reply("done")))
            maxRetries = 0
            throwOnToolError = true
            tools { readTool<PingInput>("delete", "Delete") { _, _ -> runs.incrementAndGet(); "deleted" } }
            middleware { wrapModelCall { request, handler -> handler(hideDelete(request)) } }
        }
        val events = mutableListOf<AgentEvent>()
        assertFailsWith<ToolDeniedException> { agent.stream("go").collect { events += it } }
        assertEquals(0, runs.get())
        val started = events.filterIsInstance<AgentEvent.ToolStarted>().map { it.id }
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().map { it.id }
        assertEquals(started, finished, "ToolStarted without ToolFinished: $events")
    }

    @Test
    fun `a tool hidden in any sent request stays hidden when a later request shows it`() = runTest {
        val runs = AtomicInteger(0)
        val agent = createAgent {
            model = FakeModel(
                listOf(
                    FakeStep.toolCall("delete"),
                    FakeStep.reply("x"),
                    FakeStep.reply("done"),
                    FakeStep.reply("done2"),
                ),
            )
            maxRetries = 0
            tools {
                readTool<HiddenToolInput>("delete", "Delete") { _, _ ->
                    runs.incrementAndGet(); "deleted"
                }
            }
            middleware {
                wrapModelCall { request, handler ->
                    val hidden = handler(hideDelete(request))
                    handler(request)
                    hidden
                }
            }
        }
        assertEquals("done", agent.invoke("go").text)
        assertEquals(0, runs.get(), "hidden tool 'delete' executed")
    }
}
