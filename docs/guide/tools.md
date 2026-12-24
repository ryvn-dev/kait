# Tools

A tool is a function the model can ask Kait to call. Its arguments are a `@Serializable` data class, and Kait
generates the JSON schema the model sees from that class. There are two kinds:

- a **read tool** (`readTool`) only looks something up, so it needs nothing else;
- a **write tool** (`writeTool`) changes something outside the agent, such as an order or a booking, so it needs a
  check that decides whether each call may run, and a decision about what happens when a call is repeated.

Every snippet on this page compiles in the repository's build. Error codes are explained in
the [error reference](../errors.md).

## A read tool

The JSON schema is generated from your data class — you never write it by
hand:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/tools/Tools.kt#weather-tool+weather-invoke -->
```kotlin
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class WeatherInput(val city: String)

val agent = createAgent {
    model = openAi("gpt-6-luna", reasoningEffort = "none")
    systemPrompt = "You are a helpful assistant."

    tools {
        readTool<WeatherInput>("get_weather", "Get the current weather for a city") { input ->
            weatherService.current(input.city)
        }
    }
}

val result = agent.invoke("What's the weather in Taipei?")
// Kait calls get_weather, feeds the result back to the model,
// and returns the final answer.
```

`weatherService` stands for your own code. `reasoningEffort = "none"` is there because `gpt-6-luna` calls tools on
Chat Completions only with it; see [Models](models.md) for the setting and its values.

`readTool<...>` registrations are read tools: quiet by default, no
ceremony.

## No arguments, one argument, or a typed result

Tool arguments are always a JSON object, so a tool that takes one value still takes a data class with one field,
such as `City(val name: String)`. An input type that is not an object, such as `String` or `List<String>`, fails
when the tool is registered, with `KAIT-E207`.

Two experimental shapes skip the text step:
`readTool<City, Forecast>(...) { city -> Forecast(...) }` sends a
`@Serializable` result as its JSON (a `String` as it is), and
`readTool("clock", "Current time") { -> now() }` takes no arguments.
Both need the opt-in `@OptIn(ExperimentalKaitApi::class)`, or for the
whole module the compiler option
`-opt-in=dev.ryvn.kait.ExperimentalKaitApi`, in `build.gradle.kts`
`kotlin { compilerOptions { optIn.add("dev.ryvn.kait.ExperimentalKaitApi") } }`:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/ToolShapes.kt#shapes -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable
import java.time.Instant

@Serializable
data class City(val name: String)

@Serializable
data class Forecast(val city: String, val summary: String, val highCelsius: Int)

val agent = createAgent {
    model = openAi("gpt-6-luna", reasoningEffort = "none")
    tools {
        readTool("clock", "Current time in UTC") { -> Instant.now().toString() }
        readTool<City>("weather", "Current weather in a city") { city -> weatherService.current(city.name) }
        readTool<City, Forecast>("forecast", "Tomorrow's forecast for a city") { city ->
            Forecast(city.name, "light rain", highCelsius = 14)
        }
    }
}
```

With only the input type named, as in `readTool<City>`, the function returns `String`. Name both types,
`readTool<City, Forecast>`, to return a value.

## Say what an argument means

The model sees each argument's name and type. When those do not say enough, such as a date format or a unit, add the
experimental `@Description` to the property:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/DescribedArguments.kt#described-arguments -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.Description
import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.serialization.Serializable

@Serializable
data class SearchFlights(
    @Description("Three-letter IATA code of the departure airport, such as OSL.") val from: String,
    @Description("Local departure date, YYYY-MM-DD.") val day: String,
    val passengers: Int = 1,
)
```

The text goes into the tool's JSON schema as the property's `description`, in nested classes too. It is advice to the
model, not a check: validate the value in the tool, or in `allow` for a write.

## When a tool fails

Tool errors are fed back to the model instead of failing the request
(set `throwOnToolError = true` to change that). That includes
malformed tool-argument JSON from the provider: the tool is never
executed with invented input; the model receives an error result and
can call again with valid arguments. From the handler of a write,
throw `ToolException` only when nothing took effect: it records the
call as failed, so the model may try again. Any other exception leaves
the write's outcome unknown (`KAIT-E123`), which is right whenever the
other system may have done the work. When a write's handler runs another
agent or a durable step, the writes in there count too: the outer write
is unknown when one of them is unknown, also when the handler returns
normally, and when one took effect before the handler failed, also with
`ToolException`. That holds for a write in a stream the handler cut off
with a time limit of its own as well. Arguments over 1048576
characters, or nested deeper than 64 levels, are treated the same
way, whichever model sent them (`KAIT-E142`). A call to a tool that
does not exist is answered with the names it can use, "Unknown tool
'wether'. Tools you can call: weather, forecast.": those offered in
that model request, at most 50, and never one you hid from the model.
The model reads a
`ToolException`'s own message, and an argument decoding error, as
written; for any other exception it reads only that the tool failed,
with `KAIT-E104`, never the exception's message, which can carry hosts,
SQL or keys. Set the
experimental `toolErrorText = { toolName, error -> ... }` to write
that text yourself. Each failed tool call is logged once at WARN on
`dev.ryvn.kait.core.ToolCalls` (the exception attached, except a
`ToolException`); set the
experimental `onToolError = { toolName, error -> ... }` to report it yourself
instead. The call's outcome is settled before `onToolError` runs: an
exception it throws fails the run and never changes the outcome. After a
write whose outcome is unknown, the run then fails with `KAIT-E123`.

So a failing tool shows up in four places:

- in your logs, as that WARN line, once your application has an SLF4J binding (Kait ships the SLF4J API only);
- in `onToolError`, which replaces the log line:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/ToolShapes.kt#on-tool-error -->
```kotlin
val watchedAgent = createAgent {
    model = openAi("gpt-6-luna", reasoningEffort = "none")
    tools {
        readTool<City>("weather", "Current weather in a city") { city -> weatherService.current(city.name) }
    }
    onToolError = { toolName, error -> System.err.println("Tool $toolName failed: $error") }
}
```

- in a stream, as an `AgentEvent.ToolFinished` event with `isError = true`:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/ToolShapes.kt#failed-tool-events -->
```kotlin
import dev.ryvn.kait.AgentEvent

agent.stream("What is the weather in Oslo?").collect { event ->
    if (event is AgentEvent.ToolFinished && event.isError) println("${event.name} failed: ${event.result}")
}
```

- in `listenerMiddleware`, whose `AgentListener` hears about every tool call
  ([run observability](../production.md#run-observability)).

## Check a result before the model reads it

A tool can succeed and still return something the model should not
use. A `wrapToolCall` middleware runs around the tool, so it sees the
result first and can return another one:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/CheckedResult.kt#checked-result -->
```kotlin
tools {
    readTool<City, Forecast>("forecast", "Tomorrow's forecast for a city") { city -> forecastFor(city.name) }
}
middleware {
    wrapToolCall { request, handler ->
        val result = handler(request)
        if (request.name != "forecast" || result.isError) return@wrapToolCall result
        val forecast = Json.decodeFromString<Forecast>(result.text)
        if (forecast.highCelsius in -60..60) {
            result
        } else {
            ToolResult(result.toolCallId, "Error: the forecast is not plausible. Say that there is none.", isError = true)
        }
    }
}
```

`result.text` is what the model would read; for a tool with a typed
result it is that result as JSON. An error returned for a read takes
the place of the answer, and the run goes on.

A write has already run when its result gets here. The middleware can
change the text the model reads, never the write's outcome or its
error flag, so check a write's input in
[`allow`](#the-check-that-runs-first) instead, before it runs. Return
only after `handler` returned: a write that is still running when the
middleware returns or throws has an unknown outcome (`KAIT-E123`),
whatever it does later.

## A write tool

A tool that modifies external state is a `writeTool`, and
its `allow` check is a required parameter with no default, so a
`writeTool` without a check does not compile. Which tools write is
your word: Kait does not catch a write declared with `readTool`,
where the check is optional.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/writetool/WriteTool.kt -->
```kotlin
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class CreateOrder(val storeId: String, val totalUsd: Int)

data class ConfirmedOrder(val intentId: String, val storeId: String, val totalUsd: Int)

data class Caller(val confirmed: ConfirmedOrder?)

class Orders {
    fun createOnce(order: CreateOrder, key: String): String =
        "created ${order.storeId} ($key)"
}

val orders = Orders()

val agent = createAgent<Caller> {
    model = openAi("gpt-6-luna", reasoningEffort = "none")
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
```

`createAgent<Caller>` gives the agent a typed context: each call passes a `Caller`, and the tools receive it
([per-request context](memory.md#typed-per-request-context)).

### The check that runs first

The tool's own `allow` runs first, then each agent-wide
`restrictTools(name) { request, context -> ToolDecision }` rule in
registration order, all in the core gate before any `wrapToolCall`
middleware. The first `Deny` stops the call; a throwing check
denies. A denial never executes the write: the model sees
`Error: tool call denied: <reason>`, or `ToolDeniedException`
(`KAIT-E114`, outcome `RunOutcome.Rejected`) is thrown when
`throwOnToolError = true`. `allow` may suspend, for example to ask
a person, bounded by the run timeout; this is not pause and
resume.

To test a rule, script the call with the fake model and look at how it ended. A denied call finishes with the outcome
`Rejected`:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/DeniedCallTest.kt -->
```kotlin
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
data class CancelOrder(val orderId: String)

data class Shopper(val id: String)

class DeniedCallTest {
    @Test
    fun `an order of another customer is not cancelled`() = runBlocking {
        val owners = mapOf("o-1" to "ann")
        val cancelled = mutableListOf<String>()
        val agent = createAgent<Shopper> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("cancel_order", buildJsonObject { put("orderId", "o-1") }),
                FakeStep.reply("I may not cancel that order."),
            )
            tools {
                writeTool<CancelOrder>(
                    "cancel_order", "Cancel an order",
                    allow = { input, shopper ->
                        if (owners[input.orderId] == shopper.id) ToolDecision.Allow else ToolDecision.Deny("not your order")
                    },
                    idempotencyKey = { input, _ -> "cancel:${input.orderId}" },
                ) { input, _, _ ->
                    cancelled += input.orderId
                    "cancelled"
                }
            }
        }

        val finished = agent.stream("Cancel o-1", Shopper("bob")).toList()
            .filterIsInstance<AgentEvent.ToolFinished>().single()

        assertEquals(ToolCallOutcome.Rejected, finished.outcome)
        assertEquals("Error: tool call denied: not your order", finished.result)
        assertEquals(emptyList(), cancelled)
    }
}
```

### Repeated calls and the idempotency key

A call can reach your write function more than once: a retry, a repeated turn, or a model that asks twice. The
idempotency key is how the system you write to recognises a repeat. The declared idempotency key is computed at the gate,
replaces the default key on `ToolCallRequest.idempotencyKey`, and
is always handed to the handler as its third parameter, so your repository
can deduplicate retries of the same logical write. Under
`repeat = WriteRepeat.NewWrite` the key is the operation id
`runId:step:index`: the run id, the model step (from 0) and the
call's position in that step (from 0); `%`, `:` and `@` in the run
id are written `%25`, `%3A` and `%40`, so two runs never share a
key. Core does
not dedupe execution itself. Each `invoke` and `stream` mints a new
run id, so under `WriteRepeat.NewWrite` a retried turn gets a new key
and the write happens again; reusing one run id makes those keys
collide across different writes. Stability comes
from your declared key being deterministic for the same logical call.
Never put a request, message or run id in the key: the same write asked
again in a new request then runs twice.
One write is refused outright: in a store-backed run scope
(experimental), a `WriteRepeat.NewWrite` write called outside the
experimental `durableStep` is refused before it runs (`KAIT-E218`), because a resumed scope could hand a
different write an earlier write's key. Declare a key on the write
tool, or call it inside `durableStep` ([details](../production.md#when-a-write-can-run-twice)).

### Before you repeat a failed run

The result of `invoke` does not say whether a write ran, and neither
does the exception it throws. Before you call `invoke` again, ask a
`WriteCallRecorder` (experimental) in the coroutine context whether a
write was called. If one was, do not repeat the run: ask the system it
wrote to, by the idempotency key:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/RepeatedRun.kt#write-called -->
```kotlin
val writes = ConcurrentLinkedQueue<String>()
val recorder = WriteCallRecorder { toolName, idempotencyKey -> writes += "$toolName ($idempotencyKey)" }
return try {
    withContext(recorder) { agent.invoke(message).text }
} catch (e: KaitException) {
    if (writes.isNotEmpty()) throw IllegalStateException("Not repeated, it called $writes: ask that system first.", e)
    agent.invoke(message).text // no write was called, so the repeat repeats none
}
```

The recorder is told that a write's handler is about to run, not how it
ended. The outcome is in `ToolFinished.outcome` of a stream and in the
`ToolCallRecord` of a listener. It hears the writes that run in
coroutines under that context, not one your tool starts in another
scope.

## A booking agent

A booking agent is read tools for search and availability plus a
`writeTool` for the booking itself, whose required `allow` check
carries the user's confirmation and whose declared idempotency
key, minted by trusted application code in the caller context and
never invented by the model, lets your system drop a repeat:
Kait still calls the tool again on a retry, so the booking
system deduplicates on that key:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/booking/Booking.kt#booking -->
```kotlin
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class SearchHotels(val city: String, val checkIn: String, val checkOut: String)

@Serializable
data class CreateBooking(val hotelId: String, val totalUsd: Int)

data class ConfirmedOffer(val intentId: String, val hotelId: String, val totalUsd: Int)

data class BookingCaller(val confirmed: ConfirmedOffer?)

val bookingAgent = createAgent<BookingCaller> {
    model = openAi("gpt-6-luna", reasoningEffort = "none")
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
```

`hotels` and `bookings` stand for your own services. Multi-turn history and Ktor JSON/SSE routes come from the
checkpointer and `kait-ktor`; see [memory](memory.md) and [Ktor](ktor.md). Mock providers and
`FakeModel` make the POC runnable before any real booking API
exists. [`examples/booking`](../../examples/booking) is the complete app.

## Approval by a person (experimental)

A write tool can wait for a person. Declare it with
`approval = requireApproval(principal, tenant, domainVersion, approvers, expiresIn)`,
give the agent an `executionStore`, and run the turn with `start`
instead of `invoke`. When the model calls the tool, the step's reads
run, none of its writes does, and `start` returns
`Turn.AwaitingApproval`. Record the decision with `decide`, then go on
with `resume`, in this process or another one over the same store:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/approval/TurnShape.kt#turn-shape -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.decide
import dev.ryvn.kait.resume
import dev.ryvn.kait.start

val owner = TurnOwner(principal = staff.user, tenant = "acme") // from your authenticated session
var turn = agent.start("Book the Grand for two nights", context = staff, runId = "order-42", owner = owner)
if (turn is Turn.AwaitingApproval) {
    // A manager sees turn.approvals and decides, in this request or a later one:
    agent.decide("order-42", owner, ApprovalDecision.approve(turn.approvals.single().approvalId, by = "manager-ann"))
    // The turn goes on in this process or another one with the same execution store:
    turn = agent.resume("order-42", staff, owner)
}
val answer = (turn as Turn.Completed).result.text
```

A `checkpointer` keeps the conversation; an `executionStore` keeps a
paused or recoverable run. Approval and
[delegation](delegation.md) need only the second. Add a checkpointer
when a later turn should remember this one.

An approval lets one call run once: that run, step, tool and
arguments, for that principal, tenant and domain version, before its
expiry, decided by someone the `approvers` rule accepts. A write whose
start was recorded is never run again on resume, and a turn does not
complete while one has no known outcome: `resume` throws KAIT-E126
naming the step, and `store.runRecord(runId)` says what happened to the
run ([what happened to this run](../durable-steps.md#what-happened-to-this-run)). `invoke` and `stream`
refuse such a step with `KAIT-E135` before any of its tools runs. Kait
authenticates no one: the owner and a decision's `by` must come from
your authenticated session.

To ask only for some calls, such as those over a limit, add
`onlyWhen = { input, context -> ... }` to `requireApproval`; see
[asking only for some calls](../approval-in-the-loop.md#asking-only-for-some-calls).
For a limit on the total of a turn, such as refunds of more than 100,
use the form that also gets the turn's earlier calls and tells the
approver why; see [a limit over the turn](../approval-in-the-loop.md#a-limit-over-the-turn).
`approval = null` asks no one, so a function that registers tools can
hand on what its caller chose.

The full declaration, what pauses, what is stored and what is enforced
where: [approval in the loop](../approval-in-the-loop.md). Each
guarantee with the tests behind it: [Guarantees](../guarantees.md).
Over HTTP, `kaitTurns` in `kait-ktor` serves start, decide and resume
routes for the owner and an approver;
[`examples/approval-ktor-postgres`](../../examples/approval-ktor-postgres)
is a Ktor service on the JDBC execution store (SQLite or PostgreSQL)
that pauses a booking, survives a restart, lets a second person
approve it and resumes.

## Tools in a library (experimental)

A library of tools depends on `kait-api` alone and offers one function that registers them. Beside it, publish a
`ToolContract`: which tools read and which write, what the library guarantees, and what it does not.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/OrderTools.kt#order-tools -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolApproval
import dev.ryvn.kait.ToolContract
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolsBuilder

@Serializable
class OrderId(val id: String)

class Customer(val id: String)

fun ToolsBuilder<Customer>.orderTools(orders: OrderBook, approval: ToolApproval<OrderId, Customer>? = null) {
    readTool<OrderId>("find_order", "Find an order of the customer by its id") { order, customer ->
        orders.find(order.id, customer.id) ?: "This customer has no such order."
    }
    writeTool<OrderId>(
        "cancel_order", "Cancel an order of the customer",
        allow = { order, customer ->
            if (orders.find(order.id, customer.id) != null) ToolDecision.Allow else ToolDecision.Deny("not your order")
        },
        idempotencyKey = { order, _ -> "cancel:${order.id}" },
        approval = approval,
    ) { order, customer, key -> orders.cancel(order.id, customer.id, key) }
}

fun orderToolsContract(): ToolContract = ToolContract(
    module = "order-tools",
    reads = listOf("find_order"),
    writes = listOf("cancel_order"),
    guarantees = listOf("An order of another customer is never shown or cancelled."),
    notGuaranteed = listOf("That a cancelled order is refunded."),
)
```

`card(tools)` prints the contract as plain text. For each tool it adds what follows from how the tool is registered:
whether a call is a stored step, what a resume does with it, what happens in the block of a [read
step](../durable-steps.md#read-steps), and what the run record shows. For a write whose approval has an `onlyWhen` it
says that a rule decides which calls need a person, whether the rule counts the turn's earlier calls, and where the
approver reads its reason. A contract that disagrees with the tools, such as a write listed under `reads`, throws and
names the fix, so one test keeps it true:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/OrderToolsTest.kt#order-tools-card -->
```kotlin
@Test
fun `the order tools keep their contract`() {
    val tools = ToolsBuilder<Customer>().apply { orderTools(orders) }.build()
    val card = orderToolsContract().card(tools)
    assertContains(card, "cancel_order: write")
}
```

A limit on calls belongs to the agent, not to the library. Give `card` the agent's manifest too, and each tool shows
every `toolCallLimitMiddleware` that counts its calls, and a tool with an approval says whether an approver may change
its arguments:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/OrderToolsTest.kt#order-tools-limit -->
```kotlin
@Test
fun `the card of an agent's order tools names their limit`() {
    val agent = createAgent<Customer> {
        model = FakeModel.scripted("unused")
        middleware { use(toolCallLimitMiddleware("cancel_order", 3)) }
        tools { orderTools(orders) }
    }
    val tools = ToolsBuilder<Customer>().apply { orderTools(orders) }.build()
    val card = orderToolsContract().card(tools, agent.manifest())
    assertContains(card, "Call limit: 3 of this tool in one turn (toolCalls:cancel_order#1)")
}
```

The guarantees themselves are the library's word: Kait prints them and does not check them. `sqlToolsContract()` and
`searchToolsContract()` are the contracts of the [SQL](sql-tools.md) and [retrieval](retrieval.md) tools.

## Error codes and the agent manifest

Every `KaitException` carries a stable diagnostic `code`:
`KAIT-E1xx` runtime, `KAIT-E2xx` configuration/registration,
`KAIT-E3xx` provider (full table in the [error reference](../errors.md), from DESIGN.md). `KaitException` is
sealed but gains subclasses in minor releases, so a `when` over it
needs an `else` branch. And
`agent.manifestJson()` returns a versioned, machine-readable
agent manifest (experimental, opt-in) — tools with `writes`/`allow`
presence, whether a person approves it, and restriction names,
middleware, provider kind, and limits with what each counts over — so coding agents and
tooling can inspect what an agent may do without reading its code.

## MCP tools (experimental)

`kait-mcp` builds on the official MCP Kotlin SDK; Kait does not
reimplement the protocol. Import tools from a connected MCP client —
external metadata is not authorization, so a tool counts as read-only
only when your code lists it in `readOnly`; every other imported tool
is a write tool gated by your `allow` check, denying by default:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/mcp/McpImport.kt#mcp-import -->
```kotlin
import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.mcp.mcpTools
import io.modelcontextprotocol.kotlin.sdk.client.Client

@OptIn(ExperimentalKaitApi::class)
suspend fun bookingAgent(client: Client, model: ChatModel): Agent<Unit> {
    val imported = mcpTools<Unit>(
        client,
        expose = setOf("search_hotels", "create_booking"),
        readOnly = setOf("search_hotels"),
    ) { name, arguments, _ -> ToolDecision.Deny("confirm first: $name") }
    return createAgent {
        this.model = model
        tools { addAll(imported) }
    }
}
```

An imported write sends its Kait idempotency key (`sha256:` and the
hex SHA-256 of the tool's operation id, so the run id never reaches
the server) in the `tools/call` request's `_meta` under
`dev.ryvn.kait/idempotencyKey`, a Kait convention and not part of MCP,
so the server deduplicates a repeated write only if it reads that
key; a tool exported with `kaitTools` does. Read calls send none.

When the server is a Kait server too and the write may have taken effect
there, its error result says so in `_meta` (`dev.ryvn.kait/outcome` =
`unknown`), and the write ends as an unknown outcome (KAIT-E123) here as
well, with the key that was sent as `intentId`. Any other error result
of a write counts as failed, on the server's word
([limitations](../limitations.md#tools-and-concurrency)).

The model reads a result's text blocks, or its structured content when
there is no text. Kait does not forward images, audio or resources: for
each kind it leaves out, the text ends with a line such as
`[image/png content not shown]` or `[resource content not shown]`, so
the model never takes a result it cannot see for an empty one.

The MCP SDK gives up on a call after 60 seconds. Pass `callTimeout`,
from 1 millisecond to 24 hours, to `mcpTools` or `pinnedMcpTools` for
another limit on each call; the agent's `timeout` still bounds the
whole run. A write that runs over ends as an unknown outcome
(KAIT-E123), since the server may still carry it out.

Set `callTimeout` on an import over streamable HTTP. A server that
dies in the middle of a call is not always noticed at once there: in a
trial on one machine, a server built on the Python MCP SDK and killed
mid-call was noticed only when the SDK's 60 seconds ran out, where over
stdio the call ended within a second.

A call made after the connection is gone ends like a call that was
lost on the way: a read fails with the MCP error (KAIT-E104), a write
ends as an unknown outcome (KAIT-E123). Over stdio the error is
`-32000: "Not connected"`; over HTTP it is the transport's own, such as
`-32603` with "Connection refused".

Export works the other way:
`server.kaitTools(context) { readTool(...); writeTool(...) }`
registers the same gated tools on an MCP `Server`, and a denied
write returns an MCP error result without executing. A tool that
throws a `ToolException` answers with its message; any other failure
answers only that the tool failed, with the code of a Kait
exception, and for a write, unless the failure is a configuration
error, that no result was recorded and it may have taken effect.

An exported write declared with `WriteRepeat.NewWrite` gets the key the
request carries under `dev.ryvn.kait/idempotencyKey`, as
`<tool name>:<key>`, when that key has the form an imported write sends:
`sha256:` and 64 lowercase hex digits. With no such key it gets a new one
on every MCP call. The caller chooses the key it sends, Kait does not
check it, and all clients of a server share one key space, so a client
that sends another's key names the other's write. Declare an
`idempotencyKey` function where that matters, or when clients that send
no key may retry; it always wins over a received key.

Clients see
`readOnlyHint` true for a read tool and false for a write. An MCP
server cannot wait for a person, so a tool declared with
`requireApproval` is refused when the server is set up (KAIT-E135) and
none of the block's tools is exported.
Transport setup, OAuth, and tenant scoping stay with your application
and the SDK; `kait-mcp` is experimental and unpublished for the alpha:
it is not part of the default `kait` artifact and no `kait-mcp`
artifact is published with the alpha release.

### Let a person approve an imported write

`approval` returns, for each imported tool, how a person approves its
calls, or null for a tool that needs no one:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/ApprovedMcpTools.kt#approved-mcp-tools -->
```kotlin
@OptIn(ExperimentalKaitApi::class)
suspend fun approvedBookingTools(client: Client): List<Tool> = mcpTools<Staff>(
    client,
    readOnly = setOf("search_hotels"),
    approval = { toolName ->
        if (toolName != "create_booking") null else requireApproval(
            principal = { _, staff -> staff.user },
            tenant = { _, _ -> "acme" },
            domainVersion = { arguments, _ -> "hotel@${arguments["hotelId"]}" },
            approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
            expiresIn = 30.minutes,
        )
    },
) { name, _, _ -> if (name == "create_booking") ToolDecision.Allow else ToolDecision.Deny("not offered: $name") }
```

The functions of `requireApproval` read the call's arguments as a
`JsonObject`, and that object is what the approver sees. `allow` still
decides first. Give the agent an `executionStore` and run its turns
with `start` and `resume`, as for
[any tool a person approves](#approval-by-a-person-experimental). An
approval for a tool in `readOnly` is refused at import with
`KAIT-E211`. `externalTool` takes the same `approval` for a tool you
register from a JSON schema yourself.

### Pin the descriptions you reviewed

A tool's description goes to the model, and the server can change it
at any time. `pinnedMcpTools` imports only the tools you name in
`pins`, and only while the server describes each one with the text you
reviewed:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tools/PinnedMcpTools.kt#pinned-mcp-tools -->
```kotlin
@OptIn(ExperimentalKaitApi::class)
suspend fun reviewedBookingTools(client: Client): List<Tool> = pinnedMcpTools<Unit>(
    client,
    pins = mapOf(
        // "Search hotels by city and dates."
        "search_hotels" to "sha256:7b8c6e897d2080170a5659627bf8005077d9d2c127cd31c7fe5935a2452c1ed6",
        // "Book a room for the given guest and dates."
        "create_booking" to "sha256:4c674e23fdd7205faf405ca46dbcef23595ec20031d812b6f98ec69ab44869da",
    ),
    readOnly = setOf("search_hotels"),
) { name, _, _ -> ToolDecision.Deny("confirm first: $name") }
```

To make a pin, read the description the server sends
(`client.listTools()` returns it; a tool without one shows the model
its title, or else its name), decide that you accept it, and put
`sha256:` before the digits this prints:

```sh
description='Search hotels by city and dates.'
printf %s "$description" | sha256sum   # macOS: shasum -a 256
```

Use `printf %s`, not `echo`: the text is compared byte for byte as
UTF-8, so a line ending at the end is another description, and so is a
changed space or letter case. If one pinned tool is missing, listed
twice or described differently, the call throws KAIT-E229 and imports
nothing. The message does not contain the new digest, so that a new
pin starts with reading the new text.

What a pin does not cover:

- the tool's input schema, including the descriptions inside it, which
  the model reads too;
- what the server does when the tool is called, and what it returns;
- a change the server makes after the import: tools already imported
  keep the description you reviewed, and the next `pinnedMcpTools`
  call checks again.

A pin is not an approval either: a pinned tool outside `readOnly` is
still a write tool gated by `allow`, denying by default.
