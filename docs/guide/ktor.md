# Ktor

`kait-ktor` serves an agent over HTTP: one route that answers with JSON and one that streams server-sent events.
Every Kotlin snippet on this page compiles in the repository's build, and shows the imports that the ones above it
do not. A later program may repeat them, so that it can be copied alone.

> **Note:** These two routes store no run. For a run that another instance can resume or stop, use the `kaitTurns` routes
> ([Runs that are stored](#runs-that-are-stored)).

## Dependencies

The snippets on this page use the Ktor CIO engine and, for the authenticated one, Ktor's authentication plugin:

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:0.4.0-alpha.1")
    implementation("io.github.ryvn-dev:kait-ktor:0.4.0-alpha.1")
    implementation("io.ktor:ktor-server-cio:3.6.3")
    implementation("io.ktor:ktor-server-auth:3.6.3")
}
```

`kait-ktor` depends on Ktor server core only. Your application keeps its own engine (CIO, Netty, ...) and its own
authentication. Kait is built with Ktor 3.6.3.

## Run it locally first

For a single-user server on your own machine, `allowAnonymous = true` skips authentication:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/ktorlocal/LocalChat.kt -->
```kotlin
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitAgent
import dev.ryvn.kait.openai.openAi
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing

fun main() {
    embeddedServer(CIO, port = 8080) {
        install(Kait) {
            agent = createAgent {
                model = openAi("gpt-6-luna")
                checkpointer = InMemoryCheckpointer()
            }
            allowAnonymous = true
        }
        routing {
            kaitAgent("/chat")
        }
    }.start(wait = true)
}
```

Then, from another terminal:

```bash
curl -s http://localhost:8080/chat -H 'Content-Type: application/json' \
  -d '{"message": "My name is Ryvn.", "conversationId": "c1"}'
curl -sN http://localhost:8080/chat/stream -H 'Content-Type: application/json' \
  -d '{"message": "What is my name?", "conversationId": "c1"}'
```

`allowAnonymous = true` opts into one shared anonymous namespace, for local single-user apps only: every caller shares
the same conversations. Anything other people can reach needs authentication, as in the next section.

## With your authentication

For a stateless Ktor request, omit `conversationId`. Supplying one without a checkpointer on the agent fails with
`KAIT-E210` instead of silently losing history. For multi-turn history namespaced under the authenticated principal, add
`checkpointer = InMemoryCheckpointer()`, as this snippet does.

Install your `Authentication` provider as usual, then Kait:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/ktor/KtorModule.kt -->
```kotlin
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitAgent
import dev.ryvn.kait.openai.openAi
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing

fun Application.module() {
    // install(Authentication) { ... } — your existing auth, unchanged
    install(Kait) {
        agent = createAgent {
            model = openAi("gpt-6-luna")
            systemPrompt = "You are a helpful assistant."
            checkpointer = InMemoryCheckpointer()
        }
        principalId = { call -> call.principal<UserIdPrincipal>()?.name }
    }
    routing {
        authenticate {
            kaitAgent("/chat")
        }
    }
}

fun main() {
    embeddedServer(CIO, port = 8080, module = Application::module).start(wait = true)
}
```

[`examples/ktor-chat`](../../examples/ktor-chat) is a complete app with Basic authentication and a tool.

## The two routes

`kaitAgent("/chat")` registers two routes.

`POST /chat` takes JSON and answers with JSON:

- The request is `{"message": "...", "conversationId": "support-1"}`.
- The answer is
  `{"text": "...", "finishReason": "STOP", "usage": {"inputTokens": 10, "outputTokens": 5}, "runId": "...", "eventId": "", "sequence": 0, "schemaVersion": 2}`.
- Check `finishReason`: `"LENGTH"` means the answer was truncated.
- `usage` is `null`, never zeros, when the run recorded no tokens (the provider reported none and no budget estimated
  them).
- `runId` is the id of the run that answered. `eventId` and `sequence` are for streamed events, so they are empty and 0
  here.

`POST /chat/stream` answers with Server-Sent Events. The stream opens with a `: connected` comment line, which SSE
clients ignore. The events are:

- `token`: `{"text": "..."}`
- `tool_started`: `{"id": "call_1", "name": "get_weather", "arguments": null}`
- `tool_finished`:
  `{"id": "call_1", "name": "get_weather", "result": null, "isError": false, "outcome": "Completed"}`, where `outcome`
  is `Completed`, `Failed`, `Rejected`, `Cancelled`, or `Unknown`
- `completed`: the same shape as the JSON response
- `error`: the terminal event of a run that failed (see [Errors](#errors))

The `token`, `tool_*` and `completed` bodies also carry the envelope `runId`, `eventId` (`runId:sequence`), `sequence`
(from 0 in the run) and `schemaVersion` (2). See [Streamed events](../events.md).

Tool arguments and results stay on the server (`null`) by default. To send them, set `exposeToolPayloads = true` in
`install(Kait)`. So that proxies do not kill idle streams, `: heartbeat` comment lines are sent every 15 seconds while
waiting. To change that, set `heartbeatInterval` in `install(Kait)`, or set it to `null` to disable them.

Client disconnect cancels the model call and asks running tools to stop. A handler that blocks, or a request it already
sent, can still take effect.

## Runs that are stored

A run that `kaitAgent` serves lives in the request. It is not in the execution store, also when the agent has one, so
nobody can resume it after a crash or stop it from another instance. The experimental `kaitTurns` routes store each run:

| Routes | Stored |
|---|---|
| `kaitAgent`: `POST /chat`, `POST /chat/stream` | No run. The conversation is saved when the agent has a `checkpointer`. |
| [`kaitStructuredOutput`](#one-typed-value) | No run. The conversation as above. |
| [`kaitRuns`](../events.md#the-run-routes) | No run in the execution store. Its events stay in the memory of one process, for observers. |
| `kaitTurns` | The run, its steps and its approvals, in the agent's `executionStore`. |

Give the agent an `executionStore` ([which one](../stores.md#execution-store)) and register the routes inside your
`authenticate` block. No tool has to ask for an approval:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/ktor/StoredRunsTest.kt#stored-turns -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ktor.kaitTurns
import io.ktor.server.routing.Route

fun Route.storedChat(agent: SimpleAgent) {
    kaitTurns(agent, context = { }, path = "/turns")
}
```

The client chooses the `runId`, and these routes serve the run's owner:

| Route | Does |
|---|---|
| `POST /turns/{runId}` | starts the run with the chat body; answers JSON |
| `POST /turns/{runId}/stream` | the same, as server-sent events |
| `POST /turns/{runId}/resume` | goes on with a stored run, on any instance with the same store; answers JSON |
| `POST /turns/{runId}/resume/stream` | the same, as server-sent events |
| `POST /turns/{runId}/stop` | [asks the run to stop](../durable-steps.md#stopping-a-run), whichever instance runs it |

- On a store with run leases, such as the two of Kait, a resume of a run that an instance is at work on gets 409
  `turn_running`, and one whose instance is gone goes on once its lease of 30 seconds ended
  ([Recovering turns](../durable-steps.md#recovering-turns)). Of a run without a lease, such as one that Kait 0.3 or
  earlier started, the store does not tell a dead instance from a slow one: resume it only when you know that the
  instance is gone ([Runs and versions](../stores.md#runs-and-versions)).
- A job of yours that resumes runs without a request needs the store's run id and the owner. Keep the principal and the
  client's `runId` in your own records: `turnRunIdFor(principalId, runId)` and `turnOwnerFor(principalId)` give both for
  `agent.resume`. With `tenantOf` set, they are `runIdFor(principalId, runId, tenant)` and
  `turnOwnerFor(principalId, tenant)`. The whole job is in
  [Finish the runs a stopped instance left](../recipes/finish-stopped-runs.md).

### When a client asks twice

A client that lost the answer, to a timeout or a dropped connection, sends its request again. Pass the agent's own store
as `idempotencyKeys`. That request then starts no second turn: it gets the first answer, or a 409 when the turn is still at
work or its answer was not kept ([limitations](../limitations.md)):

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/ktor/StoredRunsTest.kt#idempotency-keys -->
```kotlin
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ktor.kaitTurns
import io.ktor.server.routing.Route

fun Route.chatOnce(agent: SimpleAgent, store: ExecutionStore) {
    kaitTurns(agent, context = { }, idempotencyKeys = store)
}
```

The client makes one random key for each new request, and sends the same key when it sends that request again:

```http
POST /turns/run-1
Idempotency-Key: "8e03978e-40d5-43e8-bc93-6894a57f9324"
Content-Type: application/json

{"message": "Book the room"}
```

- While the first request is still at work, the second gets 409 `turn_running` with a `Retry-After` header. Wait that long
  and send it again.
- A key sent with another message, `conversationId` or run id gets 422 `idempotency_key_reused` (`KAIT-E290`).
- Keys belong to the principal, and to the tenant with `tenantOf`. Two users with the same key do not meet.
- The key's record and the answer are finished runs in your store, the key as a hash and the answer as text. They go when
  you [delete finished runs](../stores.md#deleting-finished-runs), and the key is new again after that.
- Without `idempotencyKeys` the header is ignored. `kaitAgent` does not read it either.

Every answer to a repeated request is in [Ktor error mapping](../ktor-errors.md#a-start-request-sent-again).

The routes for approvals, the answers and who may call what are in
[Approval turns over HTTP](../approval-in-the-loop.md#over-http-with-kait-ktor), and the failures in
[Ktor error mapping](../ktor-errors.md#turn-routes).

## Conversation ids are not identity

The conversation id that history is stored under is derived from the authenticated principal, never from the request
body. The client's `conversationId` only selects a conversation within that principal. When `principalId` comes from
your authentication, two users who send the same `conversationId` therefore get isolated histories, and guessing another
user's `conversationId` reveals nothing. Kait authenticates nobody: whoever can set the principal reads that principal's
history.

Do not key history by a client-supplied id alone, and do not derive `principalId` from a request header or body field.
Return your authenticated principal's stable id (user id, tenant + user, API-key id), or `null` when unauthenticated,
which returns `401`. Registration fails fast if no `principalId` resolver is set (`KAIT-E226`), unless
`allowAnonymous = true` is, for local single-user apps only.

When a principal id is unique only within a tenant, also set the experimental `tenantOf = { call -> ... }` from the same
authenticated session. Every built-in route then namespaces conversation and run ids under the tenant too, and a request
without a tenant is `401`.

## Errors

Failures return a structured body, and provider internals stay on the server:

```json
{"error": {"type": "provider_error", "message": "The model provider request failed. Retry later.", "retryable": true, "code": "KAIT-E301"}}
```

A tool call that is denied is not such a failure by default. The denial goes back to the model, which answers, and the
route answers `200`. On the stream, its `tool_finished` event has the outcome `Rejected`. Only an agent built with
`throwOnToolError = true` ends the run at the denial. The JSON route then answers `403` `tool_denied` (`KAIT-E114`).

Kait failures are mapped by their `KAIT-E*` code, which the body carries in `code`. The chat routes answer with these
types:

- 400: `bad_request`
- 401: `unauthorized`
- 403: `tool_denied`
- 409: `unknown_outcome` and `conversation_version_conflict`. Both are not retryable: a write may already have happened,
  or another turn was saved first, so reconcile or reload before sending again. For a write, `why` and `since` of the
  body say [what is known of it](../ktor-errors.md#the-why-and-since-fields).
- 422: `limit_exceeded`, `budget_exceeded`, `guardrail_tripwire`, `model_refusal`, `answer_rejected`. A token budget over
  every run of a key that is used up is `limit_exceeded`, not `budget_exceeded`
  ([Limits and budgets](../ktor-errors.md#limits-and-budgets)).
- 429: `rate_limited`
- 500: `tool_error`, `checkpoint_failed`, `configuration_error`, `kait_error`, `internal_error`
- 502: `provider_error`, `structured_output`
- 504: `timeout`, `tool_timeout`

The experimental run routes ([`kaitTurns`](#runs-that-are-stored) and [`kaitRuns`](../events.md#the-run-routes)) add
`execution_conflict`, `run_conflict` and `run_cancelled` (409), `event_gap` (410), `not_found` (404) and `run_capacity`
(503, retryable). The full table, with which types are retryable, is in
[Ktor error mapping](../ktor-errors.md). On the built-in routes, once a write tool ran in the request, no failure is
marked retryable. A route of your own has to say so itself (see [Writing your own route](#writing-your-own-route)).

A 429 carries `Retry-After` when the provider gave a delay, and a 503 always does. So does a 409 `turn_running`,
for a turn at work in another request, and a 409 `step_running`, for a write in the way, when the route knows how long
the wait can be ([`StepRunning`](../ktor-errors.md#steprunning)). Once a run exists, the body names it
in `runId`. On the stream route every run failure, even one before any model call, arrives as the same body in the
terminal `error` event of a `200` response, instead of `completed`.

A request body over 1 MiB or a `message` over 100000 characters is refused with `413` `payload_too_large` (`KAIT-E141`)
before anything runs. To change these limits, set `maxRequestBytes` and `maxMessageChars` in `install(Kait)`
(experimental). Every built-in POST route answers `415` unless the request's Content-Type is `application/json`.

With cookie-based authentication, also install Ktor's CSRF plugin (`io.ktor:ktor-server-csrf`) around the routes. Rate
limits stay with your application (Ktor plugins or your gateway), as do CORS and TLS.

For what each `KAIT-E` code means and what to do about it, see the [error reference](../errors.md).

## Test it

You can test a route without a server, a network or an API key, with Ktor's test host and the
[fake model](testing.md). Add both to the test dependencies:

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    testImplementation("io.github.ryvn-dev:kait-test:0.4.0-alpha.1")
    testImplementation("io.ktor:ktor-server-test-host:3.6.3")
    testImplementation(kotlin("test"))
}
```

Give your application function the agent as a parameter, so that a test can pass one with a fake model. The identity comes
from your application's own login, here Basic authentication, and the test signs in as a user would:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/ktor/ChatRouteTest.kt -->
```kotlin
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitAgent
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.request.basicAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.basic
import io.ktor.server.auth.principal
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

fun Application.chat(chatAgent: SimpleAgent) {
    install(Authentication) {
        basic {
            validate { login -> if (login.password == "secret") UserIdPrincipal(login.name) else null }
        }
    }
    install(Kait) {
        agent = chatAgent
        principalId = { call -> call.principal<UserIdPrincipal>()?.name }
    }
    routing {
        authenticate { kaitAgent("/chat") }
    }
}

class ChatRouteTest {
    private val fake = FakeModel.scripted("Hello, Ann.")
    private val chatAgent = createAgent { model = fake }

    @Test
    fun `a signed-in user gets the answer`() = testApplication {
        application { chat(chatAgent) }

        val response = client.post("/chat") {
            basicAuth("ann", "secret")
            contentType(ContentType.Application.Json)
            setBody("""{"message": "Hi"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("Hello, Ann.", body.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun `without a login the model is not asked`() = testApplication {
        application { chat(chatAgent) }

        val response = client.post("/chat") {
            contentType(ContentType.Application.Json)
            setBody("""{"message": "Hi"}""")
        }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals(0, fake.requests.size)
    }
}
```

## Typed context and multiple agents

For `Agent<C>`, resolve the per-request context from the call:

<!-- snippet: kait-ktor/src/test/kotlin/dev/ryvn/kait/ktor/ReadmeKtorExampleTest.kt#install-with-context -->
```kotlin
import dev.ryvn.kait.ktor.Kait
import io.ktor.server.application.install
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.principal

install(Kait) {
    agentWithContext(agent) { call ->
        ChatContext(userId = call.principal<UserIdPrincipal>()!!.name)
    }
    principalId = { call -> call.principal<UserIdPrincipal>()?.name }
}
```

To serve several agents from one application, pass the agent at the route instead:
`kaitAgent(supportAgent, path = "/support")` or
`kaitAgent(billingAgent, context = { call -> context }, path = "/billing")`. The installed `principalId` and heartbeat
settings apply to every route. For a typed answer instead of text, see [One typed value](#one-typed-value).

## One typed value

The experimental `kaitStructuredOutput` serves an agent at one `POST` route that answers with a value of the type the
server registered:

<!-- snippet: kait-ktor/src/test/kotlin/dev/ryvn/kait/ktor/StructuredOutputRouteTest.kt#structured-output-route -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StructuredOutput
import dev.ryvn.kait.ktor.kaitStructuredOutput
import io.ktor.server.routing.Route
import kotlinx.serialization.Serializable

@Serializable
data class Order(val id: Int, val status: String)

fun Route.orderLookup(agent: SimpleAgent) {
    kaitStructuredOutput(agent, StructuredOutput(Order.serializer()), path = "/orders/lookup")
}
```

The request is the chat request. The answer carries the value, the run id and, when the run recorded tokens, its usage:

```bash
curl -s http://localhost:8080/orders/lookup -H 'Content-Type: application/json' \
  -d '{"message": "Find order 7", "conversationId": "c1"}'
# {"value":{"id":7,"status":"shipped"},"runId":"...","usage":{"inputTokens":12,"outputTokens":3}}
```

- Register it inside your `authenticate { }` block, after `install(Kait)`. The path defaults to `/structured-output`. For
  an `Agent<C>`, pass `context = { call -> ... }`, resolved once per accepted request.
- The server alone picks the type. A client cannot send a schema or a serializer, and unknown request fields are ignored.
- Repairs of an invalid reply happen inside the run (`structuredRepairAttempts`). A reply still invalid after them is
  `502` `structured_output` (`KAIT-E105`, not retryable), and no failure body carries model text.
- The other failures answer as `POST /chat` does, never retryable once a write tool ran. Every answer is
  `Cache-Control: no-store`.
- The route does not stream, resume approvals or deduplicate requests. A repeated `POST` is a new run, so give writes a
  business key.

## Writing your own route

Three public helpers (experimental, opt-in; see [API stability](../compatibility.md#stable-and-experimental-api)) give a
route you write yourself the same behaviour as `kaitAgent`, without `install(Kait)`:

- `conversationIdFor(principalId, conversationId)` namespaces the client's conversation id under the authenticated
  principal, exactly as the built-in routes do. A null or blank id returns null, a stateless turn with no saved history,
  never a shared default conversation. A blank `principalId` is rejected. With the plugin's `tenantOf` set, the routes
  also namespace it under the tenant, as `conversationIdFor(principalId, conversationId, tenant)` does.
- `writeAgentSse(flow, heartbeatInterval = 15.seconds, exposeToolPayloads = false) { chunk -> }` writes an `AgentEvent`
  flow as the same SSE events, `: heartbeat` comments, and terminal `error` event. You supply the write.
- `kaitHttpError(error)` returns the status and `KaitErrorResponse` the built-in routes send for a failure. Unknown
  failures become a `500` with no internal detail.

<!-- snippet: kait-ktor/src/test/kotlin/dev/ryvn/kait/ktor/ReadmeKtorExampleTest.kt#support-routes -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ktor.ChatRequest
import dev.ryvn.kait.ktor.conversationIdFor
import dev.ryvn.kait.ktor.kaitHttpError
import dev.ryvn.kait.ktor.writeAgentSse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.utils.io.writeStringUtf8
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class Ticket(val category: String, val urgent: Boolean)

fun Route.supportRoutes(agent: SimpleAgent) {
    post("/support/classify") {
        val user = call.principal<UserIdPrincipal>()?.name
            ?: return@post call.respond(HttpStatusCode.Unauthorized)
        val request = Json.decodeFromString<ChatRequest>(call.receiveText())
        try {
            val ticket = agent.invoke<Ticket>(
                request.message,
                conversationIdFor(user, request.conversationId),
            )
            call.respondText(Json.encodeToString(ticket), ContentType.Application.Json)
        } catch (e: KaitException) {
            val (status, body) = kaitHttpError(e)
            call.respondText(Json.encodeToString(body), ContentType.Application.Json, status)
        }
    }
    post("/support/stream") {
        val user = call.principal<UserIdPrincipal>()?.name
            ?: return@post call.respond(HttpStatusCode.Unauthorized)
        val request = Json.decodeFromString<ChatRequest>(call.receiveText())
        val events = agent.stream(request.message, conversationIdFor(user, request.conversationId))
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respondBytesWriter(ContentType.Text.EventStream) {
            writeAgentSse(events) { chunk ->
                writeStringUtf8(chunk)
                flush()
            }
        }
    }
}
```

Register it inside `authenticate { supportRoutes(agent) }`. On the stream, a failure after the `200` arrives as the
terminal `error` event, so only the JSON route needs `kaitHttpError`.

Neither route knows whether a write tool ran, so a rate limit after one is still marked retryable. For an agent with write
tools, run the agent under a `WriteCallRecorder` and answer with `kaitHttpError(error, afterWrite)`. Request validation is
yours: the built-in routes also reject a blank `message` and a `conversationId` over 128 characters.

## In short

Install the `kait-ktor` plugin (`install(Kait) { agent = ...; principalId = ... }`) and register `kaitAgent("/chat")`
inside your `authenticate` block. You get a JSON endpoint and an SSE streaming endpoint. Conversation history is
namespaced under the authenticated principal, heartbeats keep proxies from killing idle streams, and client disconnect
cancels the model call and asks running tools to stop.
