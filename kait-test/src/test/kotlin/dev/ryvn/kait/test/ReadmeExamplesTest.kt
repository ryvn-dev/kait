@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.GuardrailStage
import dev.ryvn.kait.GuardrailTripwireException
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.StructuredOutputException
import dev.ryvn.kait.StructuredOutputFailure
import dev.ryvn.kait.TokenPricing
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.AgentListener
import dev.ryvn.kait.middleware.GuardrailResult
import dev.ryvn.kait.middleware.ModelCallRecord
import dev.ryvn.kait.middleware.RunSummary
import dev.ryvn.kait.middleware.ToolCallRecord
import dev.ryvn.kait.middleware.inputGuardrailMiddleware
import dev.ryvn.kait.middleware.listenerMiddleware
import dev.ryvn.kait.middleware.outputGuardrailMiddleware
import dev.ryvn.kait.middleware.summarizationMiddleware
import dev.ryvn.kait.middleware.toolOutputLimitMiddleware
import dev.ryvn.kait.middleware.toolTimeoutMiddleware
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@Serializable
data class WeatherInput(val city: String)

@Serializable
data class Sentiment(val label: String, val score: Double)

@Serializable
data class OrderQuery(val customerId: String)

@Serializable
data class RefundInput(val orderId: String)

@Serializable
data class CreateOrder(val storeId: String, val totalUsd: Int)

data class ConfirmedOrder(val intentId: String, val storeId: String, val totalUsd: Int)

data class Caller(val confirmed: ConfirmedOrder?)

@Serializable
data class AccountInput(val accountId: String)

data class RequestContext(val userId: String, val tenantId: String)

@Serializable
private data class SearchHotels(val city: String, val checkIn: String, val checkOut: String)

@Serializable
private data class CreateBooking(val hotelId: String, val totalUsd: Int)

data class ConfirmedOffer(val intentId: String, val hotelId: String, val totalUsd: Int)

   data class BookingCaller(val confirmed: ConfirmedOffer?)

class ReadmeExamplesTest {

    @Test
    fun `quickstart invoke`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("Coroutines are light-weight threads.")
            systemPrompt = "You are a helpful assistant."
        }
        val result = agent.invoke("Explain coroutines in one sentence.")
        assertEquals("Coroutines are light-weight threads.", result.text)
    }

    @Test
    fun `streaming events`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("a haiku here")
        }
        val lines = mutableListOf<String>()
        agent.stream("Write a haiku about Kotlin.").collect { event ->
            when (event) {
                is AgentEvent.Token -> lines += event.text
                is AgentEvent.ToolStarted -> lines += "[calling ${event.name}]"
                is AgentEvent.Completed -> lines += "[done: ${event.usage}]"
                else -> Unit
            }
        }
        assertEquals("a haiku here", lines.dropLast(1).joinToString(""))
        assertTrue(lines.last().startsWith("[done:"))
    }

    @Test
    fun `tools example`() = runTest {
        val weatherService = object {
            fun current(city: String) = "Sunny in $city"
        }
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
                FakeStep.reply("Sunny in Taipei."),
            )
            systemPrompt = "You are a helpful assistant."
            tools {
                readTool<WeatherInput>("get_weather", "Get the current weather for a city") { input ->
                    weatherService.current(input.city)
                }
            }
        }
        val result = agent.invoke("What's the weather in Taipei?")
        assertEquals("Sunny in Taipei.", result.text)
    }

    @Test
    fun `middleware example`() = runTest {
        val logs = mutableListOf<String>()
        val audit = mutableListOf<String>()
        val metrics = mutableListOf<String>()
        val strongModel = FakeModel.ofSteps(
            FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
        )
        val cheapModel = FakeModel.scripted("Sunny.")
        val agent = createAgent {
            model = strongModel
            systemPrompt = "You are a helpful assistant."
            tools {
                readTool<WeatherInput>("get_weather", "Get weather") { "Sunny" }
            }
            middleware {
                beforeAgent { state ->
                    state.withMessages(
                        state.messages.takeLast(20)
                            .dropWhile { it is Message.ToolOutput },
                    )
                }
                beforeModel { state ->
                    logs += "step ${state.step}, ${state.messages.size} messages"
                    state
                }
                wrapModelCall { request, handler ->
                    handler(request.withModel(if (request.step == 0) strongModel else cheapModel))
                }
                wrapToolCall { request, handler ->
                    audit += request.name
                    handler(request)
                }
                afterModel { state -> state }
                afterAgent { state ->
                    metrics += state.usage.toString()
                    state
                }
            }
        }
        val result = agent.invoke("Weather?")
        assertEquals("Sunny.", result.text)
        assertEquals(listOf("get_weather"), audit)
        assertEquals(2, logs.size)
        assertEquals(1, metrics.size)
    }

    @Test
    fun `retry middleware class example`() = runTest {
        class RetryMiddleware(private val maxRetries: Int = 3) : AgentMiddleware<Unit> {
            override suspend fun wrapModelCall(
                request: ModelRequest,
                context: Unit,
                handler: suspend (ModelRequest) -> ModelResponse,
            ): ModelResponse {
                var lastError: Exception? = null
                repeat(maxRetries) {
                    try {
                        return handler(request)
                    } catch (e: RateLimitException) {
                        lastError = e
                        delay(e.retryAfter ?: 1.seconds)
                    }
                }
                throw lastError!!
            }
        }

        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.error(RateLimitException()),
                FakeStep.reply("Recovered."),
            )
            middleware { use(RetryMiddleware()) }
        }
        assertEquals("Recovered.", agent.invoke("Hi").text)
    }

    @Test
    fun `structured output example`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("""{"label":"positive","score":0.95}""")
        }
        val sentiment = agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'")
        assertEquals("positive", sentiment.label)
    }

    @Test
    fun `structured output validator example`() = runTest {
        val printed = mutableListOf<String>()
        fun println(line: String) {
            printed += line
        }
        val agent = createAgent {
            model = FakeModel.scripted(
                """{"label":"positive","score":1.5}""",
                """Sure: {"label":"positive","score":2.0}""",
            )
        }
        // region validator
        val checked: Sentiment? = try {
            agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'") { s ->
                if (s.score in 0.0..1.0) null else "score must be between 0 and 1"
            }
        } catch (e: StructuredOutputException) {
            println("${e.causeKind} after ${e.attempts} replies: ${e.message}")
            null
        }
        // endregion
        assertNull(checked)
        val exhausted = createAgent {
            model = FakeModel.scripted(
                """{"label":"positive","score":1.5}""",
                """{"label":"positive","score":2.0}""",
            )
        }
        val repairs = assertFailsWith<StructuredOutputException> {
            exhausted.invoke<Sentiment>("Classify") { s ->
                if (s.score in 0.0..1.0) null else "score must be between 0 and 1"
            }
        }
        assertEquals(StructuredOutputFailure.RepairsExhausted, repairs.kind)
        assertTrue(printed.single().startsWith("Domain after 2 replies:"), printed.single())
        assertTrue("score must be between 0 and 1" in printed.single())

        val passing = createAgent {
            model = FakeModel.scripted("""Here: {"label":"positive","score":0.9}""")
        }
        val sentiment = passing.invoke<Sentiment>("Classify") { s ->
            if (s.score in 0.0..1.0) null else "score must be between 0 and 1"
        }
        assertEquals(0.9, sentiment.score)

        val throwing = createAgent {
            model = FakeModel.scripted("""{"label":"a","score":0.1}""", """{"label":"a","score":0.1}""")
        }
        val failure = assertFailsWith<StructuredOutputException> {
            throwing.invoke<Sentiment>("Classify") { error("validator bug") }
        }
        assertEquals(StructuredOutputFailure.Schema, failure.causeKind)
    }

    @Test
    fun `model call timeout setting example`() = runTest {
        val slow = FakeModel { delay(30.seconds); ModelResponse(Message.Assistant("late")) }
        val agent = createAgent {
            model = slow
            timeout = 60.seconds
            modelCallTimeout = 20.seconds
            maxRetries = 1
        }
        val error = assertFailsWith<KaitTimeoutException> { agent.invoke("Hi") }
        assertTrue(error.perModelCall)
        assertEquals(2, slow.requests.size)
    }

    @Test
    fun `per model call timeout example`() = runTest {
        val slow = FakeModel { delay(30.seconds); ModelResponse(Message.Assistant("late")) }
        val agent = createAgent {
            model = slow
            middleware {
                wrapModelCall { request, handler ->
                    withTimeoutOrNull(20.seconds) { handler(request) }
                        ?: throw ProviderException(null, "Model call exceeded 20 seconds.")
                }
            }
        }
        val error = assertFailsWith<ProviderException> { agent.invoke("Hi") }
        assertEquals("KAIT-E301: Model call exceeded 20 seconds.", error.message)
        assertEquals(1, slow.requests.size)

        val cancelling = createAgent {
            model = FakeModel { delay(30.seconds); ModelResponse(Message.Assistant("late")) }
            middleware {
                wrapModelCall { request, handler -> withTimeout(20.seconds) { handler(request) } }
            }
        }
        val cutOff = assertFailsWith<IllegalStateException> { cancelling.invoke("Hi") }
        assertTrue(cutOff.cause is TimeoutCancellationException, "$cutOff")
    }

    @Test
    fun `conversation memory example`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("Nice to meet you, Ryvn.", "Your name is Ryvn.")
            checkpointer = InMemoryCheckpointer()
        }
        agent.invoke("My name is Ryvn.", conversationId = "user-42")
        val result = agent.invoke("What's my name?", conversationId = "user-42")
        assertEquals("Your name is Ryvn.", result.text)
    }

    @Test
    fun `fake model example`() = runTest {
        // region fake-model
        val agent = createAgent {
            model = FakeModel.scripted("Hello from the fake model.")
        }

        val result = agent.invoke("Hi")
        assertEquals("Hello from the fake model.", result.text)
        // endregion
    }

    @Test
    fun `cost and content guardrails example`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("The build server is ci.corp.internal.", "All good.")
            systemPrompt = "You are a helpful assistant."

            middleware {
                use(budgetMiddleware(
                    maxTokens = 50_000,
                    maxCost = 0.25,
                    pricing = TokenPricing(inputPerMillionTokens = 0.15, outputPerMillionTokens = 0.60),
                ))
                use(inputGuardrailMiddleware("no-credentials") { text ->
                    if ("password" in text.lowercase()) GuardrailResult.Tripwire("message contains a credential")
                    else GuardrailResult.Pass
                })
                use(outputGuardrailMiddleware("no-internal-hosts") { text ->
                    if ("corp.internal" in text) GuardrailResult.Tripwire("answer names an internal host")
                    else GuardrailResult.Pass
                })
            }
        }
        val input = assertFailsWith<GuardrailTripwireException> { agent.invoke("My Password is hunter2") }
        assertEquals(GuardrailStage.Input, input.stage)
        val output = assertFailsWith<GuardrailTripwireException> { agent.invoke("Where is the build server?") }
        assertEquals(GuardrailStage.Output, output.stage)
        assertEquals("All good.", agent.invoke("Status?").text)
    }

    @Test
    fun `tool timeouts output limits and write checks example`() = runTest {
        val searched = mutableListOf<String>()
        val refunded = mutableListOf<String>()
        val orders = object {
            suspend fun search(customerId: String): String {
                searched += customerId
                delay(20.seconds)
                return "x".repeat(10_000)
            }
        }
        val payments = object {
            fun refund(orderId: String): String {
                refunded += orderId
                return "refunded $orderId"
            }
        }
        val refundPolicy = object {
            fun allows(input: RefundInput): Boolean = input.orderId == "small-1"
        }
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(name = "search_orders", arguments = buildJsonObject { put("customerId", "c-1") }, id = "call_search"),
            FakeStep.ToolCallStep(name = "issue_refund", arguments = buildJsonObject { put("orderId", "big-9") }, id = "call_big"),
            FakeStep.ToolCallStep(name = "issue_refund", arguments = buildJsonObject { put("orderId", "small-1") }, id = "call_small"),
            FakeStep.reply("Done."),
        )
        val agent = createAgent {
            this.model = model
            tools {
                readTool<OrderQuery>("search_orders", "Search a customer's orders") { input, _ ->
                    orders.search(input.customerId)
                }
                writeTool<RefundInput>(
                    "issue_refund",
                    "Refund an order",
                    allow = { input, _ ->
                        if (refundPolicy.allows(input)) ToolDecision.Allow
                        else ToolDecision.Deny("refunds over the limit need a human")
                    },
                    idempotencyKey = { input, _ -> "refund:${input.orderId}" },
                ) { input, _, _ -> payments.refund(input.orderId) }
            }

            middleware {
                use(toolTimeoutMiddleware(10.seconds, perTool = mapOf("search_orders" to 30.seconds)))
                use(toolOutputLimitMiddleware(maxChars = 8_000))
            }
        }
        assertEquals("Done.", agent.invoke("Refund my last order.").text)
        val results = model.requests.last().messages.filterIsInstance<Message.ToolOutput>()
        assertTrue(results[0].text.startsWith("x".repeat(8_000) + "\n\n[This output is not whole"))
        assertEquals("Error: tool call denied: refunds over the limit need a human", results[1].text)
        assertTrue(results[1].isError)
        assertEquals("refunded small-1", results[2].text)
        assertEquals(listOf("c-1"), searched)
        assertEquals(listOf("small-1"), refunded)
    }

    @Test
    fun `run reask example`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("x".repeat(601), "Short answer.")
            // region reask
            middleware {
                afterModel { state ->
                    val answer = state.messages.lastOrNull() as? Message.Assistant
                    if (answer != null && answer.text.length > 600) {
                        reask("Answer in at most three sentences.")
                    }
                    state
                }
            }
            // endregion
        }
        assertEquals("Short answer.", agent.invoke("Explain.").text)
    }

    @Test
    fun `run observability example`() = runTest {
        val recorded = mutableListOf<String>()
        val metrics = object {
            fun recordModelCall(duration: Duration, usage: Usage?, failed: Boolean) {
                recorded += "model failed=$failed usage=$usage"
            }

            fun recordToolCall(name: String, duration: Duration, isError: Boolean) {
                recorded += "tool $name isError=$isError"
            }

            fun recordRun(steps: Int, usage: Usage) {
                recorded += "run steps=$steps"
            }
        }

        class MetricsListener : AgentListener<Unit> {
            override suspend fun onModelCall(call: ModelCallRecord, context: Unit) {
                metrics.recordModelCall(call.duration, call.usage, failed = call.error != null)
            }

            override suspend fun onToolCall(call: ToolCallRecord, context: Unit) {
                metrics.recordToolCall(call.name, call.duration, call.isError)
            }

            override suspend fun onRunEnd(run: RunSummary, context: Unit) {
                metrics.recordRun(run.steps, run.usage)
            }
        }

        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.error(RateLimitException()),
                FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
                FakeStep.reply("Sunny."),
            )
            tools { readTool<WeatherInput>("get_weather", "Get weather") { "Sunny" } }
            middleware { use(listenerMiddleware(MetricsListener())) }
        }
        assertEquals("Sunny.", agent.invoke("Weather?").text)
        assertEquals(
            listOf(
                "model failed=false usage=${Usage(10, 5)}",
                "tool get_weather isError=false",
                "model failed=false usage=${Usage(10, 5)}",
            ),
            recorded.dropLast(1),
        )
        assertTrue(recorded.last().startsWith("run steps="))
    }

    @Test
    fun `long conversations example`() = runTest {
        val summarizer = FakeModel { ModelResponse(Message.Assistant("The user asked about orders."), Usage(1, 1)) }
        val chat = FakeModel { ModelResponse(Message.Assistant("ok"), Usage(1, 1)) }

        val agent = createAgent {
            model = chat
            checkpointer = InMemoryCheckpointer()
            middleware {
                use(summarizationMiddleware(summarizer, triggerTokens = 60_000))
            }
        }
        repeat(30) { agent.invoke("q".repeat(10_000), conversationId = "t1") }
        assertEquals(1, summarizer.requests.size)
        val sent = chat.requests.last().messages
        assertEquals(
            Message.User("Here is a summary of the conversation to date:\n\nThe user asked about orders."),
            sent.first(),
        )
        assertTrue(sent.size < 60)
    }

    @Test
    fun `write tool with allow check and idempotency key example`() = runTest {
        val created = mutableListOf<String>()

        class Orders {
            fun createOnce(order: CreateOrder, key: String): String =
                "created ${order.storeId} ($key)".also { created += it }
        }

        val orders = Orders()

        fun agentWith(model: FakeModel) = createAgent<Caller> {
            this.model = model
            tools {
                writeTool<CreateOrder>(
                    "purchase_create", "Create a purchase order",
                    allow = { input, caller ->
                        val confirmed = caller.confirmed
                        when {
                            confirmed == null -> ToolDecision.Deny("order needs user confirmation")
                            input.storeId != confirmed.storeId || input.totalUsd != confirmed.totalUsd ->
                                ToolDecision.Deny("order differs from what the user confirmed")
                            else -> ToolDecision.Allow
                        }
                    },
                    idempotencyKey = { _, caller -> caller.confirmed?.intentId ?: "unconfirmed" },
                ) { input, _, key -> orders.createOnce(input, key) }
            }
        }

        val order = buildJsonObject {
            put("storeId", "s1"); put("totalUsd", 42)
        }
        val allowed = FakeModel.ofSteps(FakeStep.toolCall("purchase_create", order), FakeStep.reply("Ordered."))
        assertEquals("Ordered.", agentWith(allowed).invoke("Buy", context = Caller(ConfirmedOrder("intent-1", "s1", 42))).text)
        assertEquals(listOf("created s1 (intent-1)"), created)

        val denied = FakeModel.ofSteps(FakeStep.toolCall("purchase_create", order), FakeStep.reply("Not allowed."))
        assertEquals("Not allowed.", agentWith(denied).invoke("Buy", context = Caller(null)).text)
        assertEquals(listOf("created s1 (intent-1)"), created)
        val denial = denied.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals("Error: tool call denied: order needs user confirmation", denial.text)
    }

    @Test
    fun `reusable middleware class example`() = runTest {
        val recorded = mutableListOf<Pair<Long, Usage?>>()
        val metrics = object {
            fun recordModelCall(nanos: Long, usage: Usage?) {
                recorded += nanos to usage
            }
        }

        // region audit-middleware
        class AuditMiddleware : AgentMiddleware<Unit> {
            override suspend fun wrapModelCall(
                request: ModelRequest,
                context: Unit,
                handler: suspend (ModelRequest) -> ModelResponse,
            ): ModelResponse {
                val started = System.nanoTime()
                val response = handler(request)
                metrics.recordModelCall(System.nanoTime() - started, response.usage)
                return response
            }
        }
        // endregion

        val agent = createAgent {
            model = FakeModel.scripted("Hi.")
            middleware { use(AuditMiddleware()) }
        }
        assertEquals("Hi.", agent.invoke("Hello").text)
        val (nanos, usage) = recorded.single()
        assertTrue(nanos >= 0)
        assertEquals(Usage(10, 5), usage)
    }

    @Test
    fun `typed per-request context example`() = runTest {
        val accounts = object {
            fun find(accountId: String, tenantId: String): String = "account $accountId in $tenantId"
        }
        val logged = mutableListOf<String>()
        val audit = object {
            fun log(userId: String, messages: Int) {
                logged += "$userId:$messages"
            }
        }
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("lookup_account", buildJsonObject { put("accountId", "a-1") }),
            FakeStep.reply("Found it."),
        )

        val agent = createAgent<RequestContext> {
            this.model = model
            checkpointer = InMemoryCheckpointer()
            tools {
                readTool<AccountInput>("lookup_account", "Look up an account") { input, context ->
                    accounts.find(input.accountId, tenantId = context.tenantId)
                }
            }
            middleware {
                beforeAgent { state, context ->
                    audit.log(context.userId, state.messages.size)
                    state
                }
            }
        }

        val message = "Show account a-1"
        val sessionId = "session-1"
        val userId = "user-1"
        val tenantId = "tenant-1"
        val result = agent.invoke(message, RequestContext(userId, tenantId), conversationId = sessionId)
        assertEquals("Found it.", result.text)
        val toolResult = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals("account a-1 in tenant-1", toolResult.text)
        assertEquals(listOf("user-1:1"), logged)
    }

    @Test
    fun `booking agent example`() = runTest {
        val hotels = object {
            fun search(input: SearchHotels) = "hotel-1 in ${input.city}"
        }
        val created = mutableListOf<String>()
        val bookings = object {
            fun createOnce(input: CreateBooking, key: String): String {
                created += key
                return "booked ${input.hotelId} ($key)"
            }
        }
        val bookingAgent = createAgent<BookingCaller> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("search_hotels", buildJsonObject {
                    put("city", "Taipei"); put("checkIn", "2027-01-10"); put("checkOut", "2027-01-12")
                }),
                FakeStep.toolCall("create_booking", buildJsonObject {
                    put("hotelId", "hotel-1"); put("totalUsd", 240)
                }),
                FakeStep.reply("Booked hotel-1."),
            )
            tools {
                readTool<SearchHotels>("search_hotels", "Search hotels by city and dates") { input ->
                    hotels.search(input)
                }
                writeTool<CreateBooking>(
                    "create_booking", "Create a booking after the user confirms",
                    allow = { input, caller ->
                        val offer = caller.confirmed
                        when {
                            offer == null -> ToolDecision.Deny("booking needs user confirmation")
                            input.hotelId != offer.hotelId || input.totalUsd != offer.totalUsd ->
                                ToolDecision.Deny("booking differs from the offer the user confirmed")
                            else -> ToolDecision.Allow
                        }
                    },
                    idempotencyKey = { _, caller -> caller.confirmed?.intentId ?: "unconfirmed" },
                ) { input, _, key -> bookings.createOnce(input, key) }
            }
        }
        val result = bookingAgent.invoke("Book it", context = BookingCaller(ConfirmedOffer("intent-1", "hotel-1", 240)))
        assertEquals(listOf("intent-1"), created)
        assertEquals("Booked hotel-1.", result.text)
    }
}
