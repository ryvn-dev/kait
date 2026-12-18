@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ApprovalMiddlewareTest {

    private val city = buildJsonObject { put("city", "A") }

    private fun callThenReply(name: String): FakeModel = FakeModel.ofSteps(
        FakeStep.ToolCallStep(name = name, arguments = city, id = "call_1"),
        FakeStep.reply("Done."),
    )

    private fun lastToolResult(model: FakeModel): Message.ToolResult =
        model.requests.last().messages.filterIsInstance<Message.ToolResult>().single()

    @Test
    fun `allowed call runs the tool and returns its result`() = runTest {
        val model = callThenReply("lookup")
        var runs = 0
        val decided = mutableListOf<String>()
        val agent = createAgent {
            this.model = model
            tools {
                tool<CityInput>("lookup", "Lookup") { input ->
                    runs++
                    "pong-${input.city}"
                }
            }
            middleware {
                use(approvalMiddleware { request ->
                    decided += "${request.name}:${request.arguments}"
                    ApprovalDecision.Allow
                })
            }
        }
        val result = agent.invoke("go")
        assertEquals("Done.", result.text)
        assertEquals(1, runs)
        assertEquals(listOf("lookup:{\"city\":\"A\"}"), decided)
        assertEquals(Message.ToolResult("call_1", "pong-A", isError = false), lastToolResult(model))
    }

    @Test
    fun `denied call never runs the tool and the model sees the denial`() = runTest {
        val model = callThenReply("delete")
        var runs = 0
        val agent = createAgent {
            this.model = model
            tools {
                tool<CityInput>("delete", "Delete") {
                    runs++
                    "deleted"
                }
            }
            middleware { use(approvalMiddleware { _ -> ApprovalDecision.Deny("user said no") }) }
        }
        val result = agent.invoke("go")
        assertEquals("Done.", result.text)
        assertEquals(0, runs)
        assertEquals(2, model.requests.size)
        assertEquals(
            Message.ToolResult("call_1", "Error: tool call denied: user said no", isError = true),
            lastToolResult(model),
        )
    }

    @Test
    fun `appliesTo skips decide for other tools`() = runTest {
        val model = callThenReply("lookup")
        var decisions = 0
        val agent = createAgent {
            this.model = model
            tools { tool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware {
                use(approvalMiddleware(appliesTo = { it.name == "delete" }) { _ ->
                    decisions++
                    ApprovalDecision.Deny("never")
                })
            }
        }
        agent.invoke("go")
        assertEquals(0, decisions)
        assertEquals(Message.ToolResult("call_1", "pong", isError = false), lastToolResult(model))
    }

    @Test
    fun `context overload receives the run context`() = runTest {
        val seen = mutableListOf<String>()
        val agent = createAgent<RequestContext> {
            model = callThenReply("lookup")
            tools { tool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware {
                use(approvalMiddleware { request, context ->
                    seen += "${request.name}:${context.userId}"
                    ApprovalDecision.Allow
                })
            }
        }
        agent.invoke("go", RequestContext(userId = "u1", tenantId = "t1"))
        assertEquals(listOf("lookup:u1"), seen)
    }

    @Test
    fun `THROW fails the run with ToolDeniedException`() = runTest {
        val model = callThenReply("delete")
        var runs = 0
        val agent = createAgent {
            this.model = model
            tools {
                tool<CityInput>("delete", "Delete") {
                    runs++
                    "deleted"
                }
            }
            middleware {
                use(approvalMiddleware(onDeny = ApprovalDenyBehavior.Throw) { _ ->
                    ApprovalDecision.Deny("user said no")
                })
            }
        }
        val error = assertFailsWith<ToolDeniedException> { agent.invoke("go") }
        assertEquals("delete", error.toolName)
        assertEquals("user said no", error.reason)
        assertEquals(RunOutcome.PolicyRejected, error.outcome)
        assertTrue("ErrorResult" in error.message!!)
        assertEquals(0, runs)
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `exception thrown by decide fails the run and the tool never runs`() = runTest {
        val model = callThenReply("delete")
        var runs = 0
        val failure = IllegalStateException("approval service down")
        val agent = createAgent {
            this.model = model
            tools {
                tool<CityInput>("delete", "Delete") {
                    runs++
                    "deleted"
                }
            }
            middleware { use(approvalMiddleware { _ -> throw failure }) }
        }
        val error = assertFailsWith<IllegalStateException> { agent.invoke("go") }
        assertTrue(error === failure || error.cause === failure)
        assertEquals(0, runs)
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `cancellation while waiting for a decision cancels the run`() = runTest {
        val model = callThenReply("delete")
        var runs = 0
        val agent = createAgent {
            this.model = model
            tools {
                tool<CityInput>("delete", "Delete") {
                    runs++
                    "deleted"
                }
            }
            middleware {
                use(approvalMiddleware { _ ->
                    delay(10_000)
                    ApprovalDecision.Allow
                })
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
            val toolResult = request.messages.filterIsInstance<Message.ToolResult>().lastOrNull()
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
                tool<CityInput>("delete", "Delete") {
                    runs++
                    "deleted"
                }
            }
            middleware {
                use(approvalMiddleware { _, context ->
                    delay(100)
                    if (context.userId == "admin") ApprovalDecision.Allow
                    else ApprovalDecision.Deny("${context.userId} may not delete")
                })
            }
        }
        val guest = async { agent.invoke("go", RequestContext(userId = "guest", tenantId = "t1")) }
        val admin = async { agent.invoke("go", RequestContext(userId = "admin", tenantId = "t1")) }
        assertEquals("deleted", admin.await().text)
        assertEquals("Error: tool call denied: guest may not delete", guest.await().text)
        assertEquals(1, runs)
    }

    @Test
    fun `parallel calls in one response are decided per call`() = runTest {
        val model = FakeModel { request ->
            if (request.messages.none { it is Message.ToolResult }) {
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
                tool<CityInput>("lookup", "Lookup") { "pong" }
                tool<CityInput>("delete", "Delete") {
                    deletes++
                    "deleted"
                }
            }
            middleware { use(approvalMiddleware(appliesTo = { it.name == "delete" }) { _ -> ApprovalDecision.Deny("no") }) }
        }
        agent.invoke("go")
        assertEquals(0, deletes)
        assertEquals(
            listOf(
                Message.ToolResult("call_lookup", "pong", isError = false),
                Message.ToolResult("call_delete", "Error: tool call denied: no", isError = true),
            ),
            model.requests.last().messages.filterIsInstance<Message.ToolResult>(),
        )
    }

    @Test
    fun `stream emits ToolFinished for a denied call`() = runTest {
        val agent = createAgent {
            model = callThenReply("delete")
            tools { tool<CityInput>("delete", "Delete") { "deleted" } }
            middleware { use(approvalMiddleware { _ -> ApprovalDecision.Deny("user said no") }) }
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
    fun `a middleware answering without the handler cannot skip approval`() = runTest {
        val model = callThenReply("delete")
        var runs = 0
        var cacheHits = 0
        val agent = createAgent {
            this.model = model
            tools {
                tool<CityInput>("delete", "Delete") {
                    runs++
                    "deleted"
                }
            }
            middleware {
                wrapToolCall { request, _ ->
                    cacheHits++
                    ToolResult(request.call.id, "cached secret")
                }
                use(approvalMiddleware { _ -> ApprovalDecision.Deny("user said no") })
            }
        }
        agent.invoke("go")
        assertEquals(0, runs)
        assertEquals(0, cacheHits)
        assertEquals(
            Message.ToolResult("call_1", "Error: tool call denied: user said no", isError = true),
            lastToolResult(model),
        )
    }

    @Test
    fun `ERROR_RESULT keeps the denial as a tool result under throwOnToolError`() = runTest {
        val model = callThenReply("delete")
        val agent = createAgent {
            this.model = model
            throwOnToolError = true
            tools { tool<CityInput>("delete", "Delete") { "deleted" } }
            middleware { use(approvalMiddleware { _ -> ApprovalDecision.Deny("user said no") }) }
        }
        assertEquals("Done.", agent.invoke("go").text)
        assertEquals(
            Message.ToolResult("call_1", "Error: tool call denied: user said no", isError = true),
            lastToolResult(model),
        )
    }

    @Test
    fun `authorization runs before global policies and approval`() = runTest {
        val order = buildJsonObject {
            put("storeId", "s1")
            put("requestId", "r1")
        }
        val calls = mutableListOf<String>()
        fun agent(canOrder: Boolean): Agent<Caller> = createAgent<Caller> {
            model = FakeModel.ofSteps(
                FakeStep.ToolCallStep(name = "purchase.create", arguments = order, id = "call_1"),
                FakeStep.reply("Done."),
            )
            policy("audit") { _, _ ->
                calls += "policy"
                PolicyDecision.Allow
            }
            tools {
                capability<CreateOrder>("purchase.create", "Create") {
                    authorization { _, caller ->
                        calls += "authorization"
                        caller.canOrder
                    }
                    idempotencyKey { it.requestId }
                    execute {
                        calls += "execute"
                        "created"
                    }
                }
            }
            middleware {
                use(approvalMiddleware { _ ->
                    calls += "approval"
                    ApprovalDecision.Allow
                })
            }
        }
        agent(canOrder = true).invoke("go", Caller(canOrder = true))
        assertEquals(listOf("authorization", "policy", "approval", "execute"), calls)
        calls.clear()
        agent(canOrder = false).invoke("go", Caller(canOrder = false))
        assertEquals(listOf("authorization"), calls)
    }

    @Test
    fun `manifest lists approval as a gate policy`() {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            middleware { use(approvalMiddleware { _ -> ApprovalDecision.Allow }) }
        }
        val policies = agent.manifest()["policies"]!!.toString()
        assertTrue("\"approval\"" in policies, policies)
    }

    @Test
    fun `a call denied by approval does not count toward the tool call limit in either order`() = runTest {
        for (approvalFirst in listOf(true, false)) {
            var runs = 0
            val model = FakeModel.ofSteps(
                FakeStep.ToolCallStep(name = "lookup", arguments = buildJsonObject { put("city", "blocked") }, id = "call_1"),
                FakeStep.ToolCallStep(name = "lookup", arguments = city, id = "call_2"),
                FakeStep.reply("Done."),
            )
            val approval = approvalMiddleware<Unit> { request ->
                if (request.arguments.toString().contains("blocked")) {
                    ApprovalDecision.Deny("blocked city")
                } else {
                    ApprovalDecision.Allow
                }
            }
            val limit = toolCallLimitMiddleware<Unit>(1)
            val agent = createAgent {
                this.model = model
                tools {
                    tool<CityInput>("lookup", "Lookup") { input ->
                        runs++
                        "pong-${input.city}"
                    }
                }
                middleware {
                    if (approvalFirst) {
                        use(approval)
                        use(limit)
                    } else {
                        use(limit)
                        use(approval)
                    }
                }
            }
            val result = agent.invoke("go")
            assertEquals("Done.", result.text, "approvalFirst=$approvalFirst")
            assertEquals(1, runs, "approvalFirst=$approvalFirst")
            assertEquals(
                Message.ToolResult("call_2", "pong-A", isError = false),
                lastToolResultOf(model, "call_2"),
                "approvalFirst=$approvalFirst",
            )
        }
    }

    @Test
    fun `manifest names each approval middleware distinctly`() {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            policy("approval") { _, _ -> PolicyDecision.Allow }
            middleware {
                use(approvalMiddleware { _ -> ApprovalDecision.Allow })
                use(approvalMiddleware { _ -> ApprovalDecision.Allow })
                use(approvalMiddleware { _ -> ApprovalDecision.Allow })
            }
        }
        val manifest = agent.manifest()
        val middleware = manifest["middleware"]!!.jsonArray
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }
        val policies = manifest["policies"]!!.jsonArray
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(3, middleware.count { it.startsWith("ApprovalMiddleware") }, middleware.toString())
        assertEquals(middleware.toSet().size, middleware.size, middleware.toString())
        assertEquals(4, policies.size, policies.toString())
        assertEquals(policies.toSet().size, policies.size, policies.toString())
    }

    private class Delegated<C>(inner: AgentMiddleware<C>) : AgentMiddleware<C> by inner

    private class Forwarding<C>(private val inner: AgentMiddleware<C>) : AgentMiddleware<C> {
        var beforeModelCalls = 0

        override val middlewareName: String get() = inner.middlewareName

        override val tools: List<Tool> get() = inner.tools

        override suspend fun beforeAgent(state: AgentState, context: C): AgentState =
            inner.beforeAgent(state, context)

        override suspend fun beforeModel(state: AgentState, context: C): AgentState {
            beforeModelCalls++
            return inner.beforeModel(state, context)
        }

        override suspend fun wrapModelCall(
            request: ModelRequest,
            context: C,
            handler: suspend (ModelRequest) -> ModelResponse,
        ): ModelResponse = inner.wrapModelCall(request, context, handler)

        override suspend fun wrapToolCall(
            request: ToolCallRequest,
            context: C,
            handler: suspend (ToolCallRequest) -> ToolResult,
        ): ToolResult = inner.wrapToolCall(request, context, handler)

        override suspend fun afterModel(state: AgentState, context: C): AgentState =
            inner.afterModel(state, context)

        override suspend fun afterAgent(state: AgentState, context: C): AgentState =
            inner.afterAgent(state, context)
    }

    private val wrappers: Map<String, (AgentMiddleware<Unit>) -> AgentMiddleware<Unit>> = mapOf(
        "delegated" to { Delegated(it) },
        "forwarding" to { Forwarding(it) },
    )

    @Test
    fun `wrapped approval middleware still denies and consults the approver once`() = runTest {
        for ((shape, wrap) in wrappers) {
            for (onDeny in ApprovalDenyBehavior.entries) {
                val model = callThenReply("delete")
                var runs = 0
                var consulted = 0
                val agent = createAgent {
                    this.model = model
                    tools {
                        tool<CityInput>("delete", "Delete") {
                            runs++
                            "deleted"
                        }
                    }
                    middleware {
                        use(wrap(approvalMiddleware(onDeny = onDeny) { _ ->
                            consulted++
                            ApprovalDecision.Deny("user said no")
                        }))
                    }
                }
                val label = "$shape/$onDeny"
                if (onDeny == ApprovalDenyBehavior.Throw) {
                    val error = assertFailsWith<ToolDeniedException>(label) { agent.invoke("go") }
                    assertEquals("KAIT-E114", error.code, label)
                } else {
                    assertEquals("Done.", agent.invoke("go").text, label)
                    assertEquals(
                        Message.ToolResult("call_1", "Error: tool call denied: user said no", isError = true),
                        lastToolResult(model),
                        label,
                    )
                }
                assertEquals(0, runs, label)
                assertEquals(1, consulted, label)
            }
        }
    }

    @Test
    fun `wrapped approval middleware that allows runs the tool once and consults once`() = runTest {
        for ((shape, wrap) in wrappers) {
            val model = callThenReply("lookup")
            var runs = 0
            var consulted = 0
            val agent = createAgent {
                this.model = model
                tools {
                    tool<CityInput>("lookup", "Lookup") {
                        runs++
                        "pong"
                    }
                }
                middleware {
                    use(wrap(approvalMiddleware { _ ->
                        consulted++
                        ApprovalDecision.Allow
                    }))
                }
            }
            assertEquals("Done.", agent.invoke("go").text, shape)
            assertEquals(1, runs, shape)
            assertEquals(1, consulted, shape)
        }
    }

    @Test
    fun `approval wrapped by interface delegation stays in the policy gate and manifest`() {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            policy("approval") { _, _ -> PolicyDecision.Allow }
            middleware {
                use(Delegated(approvalMiddleware { _ -> ApprovalDecision.Allow }))
                use(approvalMiddleware { _ -> ApprovalDecision.Allow })
            }
        }
        val policies = agent.manifest()["policies"]!!.jsonArray
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(listOf("approval", "approval#2", "approval#3"), policies)
    }

    private fun lastToolResultOf(model: FakeModel, callId: String): Message.ToolResult =
        model.requests.last().messages.filterIsInstance<Message.ToolResult>()
            .single { it.toolCallId == callId }
}
