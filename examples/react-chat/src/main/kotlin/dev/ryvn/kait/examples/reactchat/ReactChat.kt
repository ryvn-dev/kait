@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.reactchat

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.OpenAiApi
import dev.ryvn.kait.openai.OpenAiChatModel
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.LocalDate
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Serializable
data class SalesInput(val storeId: String)

@Serializable
data class PurchaseOrderInput(val storeId: String, val item: String, val quantity: Int)

/** What the server knows of a run. A store orders an item once a [day], so an order asked again in a new run keeps its key. */
class RunContext(val runId: String, val store: RunStore, val day: LocalDate = LocalDate.now())

/** One write-tool call waiting for a human; parallel calls each get their own [id]. */
class PendingApproval(val id: String, val detail: JsonObject) {
    val decision = CompletableDeferred<Boolean>()
}

const val APPROVAL_TOKEN_HEADER = "X-Approval-Token"
const val RUN_ID_HEADER = "X-Run-Id"

/**
 * One run's state. [record] appends to an append-only event log, the single source of truth:
 * every SSE subscriber reads the log from its own index, so a slow or reconnecting client
 * never loses an event. Past [maxEvents], answer tokens are no longer logged (one
 * `tokens_truncated` event says so; the snapshot's `answer` still has the whole text), which
 * bounds a run's memory; every other event is always logged.
 */
class RunState(
    val id: String,
    val message: String,
    val approvalToken: String = newApprovalToken(),
    private val maxEvents: Int = 5_000,
) {
    private val log = mutableListOf<JsonObject>()
    private val logSize = MutableStateFlow(0)
    private var tokensTruncated = false
    var status: String = "running"
    var answer: String = ""
    var waitingFor: String? = null
    private val pendingApprovals = LinkedHashMap<String, PendingApproval>()
    var round: Int = 0
    var modelCalls: Int = 0
    var toolCalls: Int = 0
    var currentTool: String? = null
    var where: String = "starting"
    var why: String = "the run was started"
    var lastResult: String? = null

    val eventCount: Int get() = logSize.value

    private val finished: Boolean get() = status == "completed" || status == "failed"

    @Synchronized
    fun record(event: JsonObject) {
        val type = event["type"]?.jsonPrimitive?.content
        when (type) {
            "token" -> answer += event["text"]?.jsonPrimitive?.content ?: ""
            "approval_required" -> {
                status = "awaiting_approval"
                waitingFor = "human approval"
                where = "write tool allow check"
                why = "the model requested a write and a human must decide"
            }
            "approval_decided" -> {
                lastResult = if (event["approved"]?.jsonPrimitive?.content == "true") "approved" else "denied"
                if (pendingApprovals.isEmpty()) {
                    status = "running"
                    waitingFor = null
                    where = "tool execution"
                    why = "the human decided; the gate applies the decision"
                }
            }
            "completed" -> {
                status = "completed"
                waitingFor = null
                currentTool = null
                where = "finished"
                why = "the model answered without requesting more tools"
                lastResult = "answer completed"
            }
            "error" -> {
                status = "failed"
                waitingFor = null
                currentTool = null
                where = "failed"
                why = "the run ended with an error"
                lastResult = event["code"]?.jsonPrimitive?.content ?: "error"
            }
            "tool_started" -> {
                toolCalls++
                currentTool = event["name"]?.jsonPrimitive?.content
                if (status != "awaiting_approval") {
                    waitingFor = currentTool
                    where = "tool execution"
                    why = "the model requested this tool and the gate allowed it"
                }
            }
            "tool_finished" -> {
                if (pendingApprovals.isEmpty()) {
                    waitingFor = "model"
                    where = "returning tool result to the model"
                    why = "the tool finished; the model decides the next step"
                }
                lastResult = "${event["name"]?.jsonPrimitive?.content} ${event["outcome"]?.jsonPrimitive?.content}"
                currentTool = null
            }
            "model_step" -> {
                round++
                modelCalls++
                waitingFor = "model"
                where = "model call"
                why = if (round == 1) "the user message starts the run" else "the previous step finished"
            }
            "model_responded" -> {
                where = "model response received"
                why = "the runtime applies the response: tools, re-ask, or finish"
                lastResult = "model responded"
            }
        }
        if (type == "token" && log.size >= maxEvents) {
            if (!tokensTruncated) {
                tokensTruncated = true
                log += step("tokens_truncated", "message" to "Read GET /runs/$id for the whole answer.")
            }
        } else {
            log += event
        }
        logSize.value = log.size
    }

    /** Events from index [from] on; completes after the run's last event (`completed` or `error`). */
    fun events(from: Int = 0): Flow<JsonObject> = flow {
        var next = from.coerceAtLeast(0)
        while (true) {
            val (batch, done) = synchronized(this@RunState) {
                log.subList(next.coerceAtMost(log.size), log.size).toList() to finished
            }
            batch.forEach { emit(it) }
            next += batch.size
            if (done) return@flow
            logSize.first { it > next }
        }
    }

    @Synchronized
    fun requestApproval(detail: JsonObject): PendingApproval {
        val approvalId = UUID.randomUUID().toString()
        val pending = PendingApproval(approvalId, buildJsonObject {
            put("approvalId", approvalId)
            detail.forEach { (key, value) -> put(key, value) }
        })
        pendingApprovals[pending.id] = pending
        record(buildJsonObject {
            put("type", "approval_required")
            put("approval", pending.detail)
        })
        return pending
    }

    @Synchronized
    fun pendingApproval(approvalId: String): PendingApproval? = pendingApprovals[approvalId]

    @Synchronized
    fun finishApproval(pending: PendingApproval, approved: Boolean) {
        pendingApprovals.remove(pending.id)
        record(buildJsonObject {
            put("type", "approval_decided")
            put("approvalId", pending.id)
            put("approved", approved)
        })
    }

    fun acceptsApprovalToken(token: String?): Boolean =
        token != null && MessageDigest.isEqual(token.toByteArray(), approvalToken.toByteArray())

    @Synchronized
    fun snapshot(): JsonObject = buildJsonObject {
        put("runId", id)
        put("status", status)
        put("message", message)
        put("answer", answer)
        waitingFor?.let { put("waitingFor", it) }
        putJsonArray("pendingApprovals") { pendingApprovals.values.forEach { add(it.detail) } }
        putJsonObject("inspect") {
            put("where", where)
            put("why", why)
            waitingFor?.let { put("waitingFor", it) }
            lastResult?.let { put("lastResult", it) }
            currentTool?.let { put("currentTool", it) }
            put("round", round)
            put("modelCalls", modelCalls)
            put("toolCalls", toolCalls)
            put("pendingApprovals", pendingApprovals.size)
        }
        putJsonArray("steps") { log.forEach { add(it) } }
    }
}

fun newApprovalToken(): String {
    val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

class RunStore(
    private val finishedRetention: Duration = 5.minutes,
    private val approvalTimeout: Duration = 110.seconds,
) {
    private val runs = ConcurrentHashMap<String, RunState>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun get(id: String): RunState? = runs[id]

    fun latest(): RunState? = runs.values.maxByOrNull { it.eventCount }

    fun start(message: String, agentFor: (String) -> Agent<RunContext>): RunState {
        val run = RunState(UUID.randomUUID().toString(), message)
        runs[run.id] = run
        run.record(step("run_started", "runId" to run.id))
        scope.launch {
            try {
                agentFor(message).stream(message, context = RunContext(run.id, this@RunStore)).collect { event ->
                    run.record(event.toStep())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: KaitException) {
                System.err.println("Run ${run.id} failed: ${e.message}")
                run.record(buildJsonObject {
                    put("type", "error")
                    put("code", e.code)
                    put("message", "The run failed.")
                })
            } catch (e: Exception) {
                System.err.println("Run ${run.id} failed: $e")
                run.record(step("error", "message" to "The run failed."))
            }
            delay(finishedRetention)
            runs.remove(run.id, run)
        }
        return run
    }

    suspend fun awaitApproval(runId: String, input: PurchaseOrderInput): Boolean {
        val run = runs[runId] ?: return false
        val pending = run.requestApproval(buildJsonObject {
            put("tool", "create_purchase_order")
            put("storeId", input.storeId)
            put("item", input.item)
            put("quantity", input.quantity)
        })
        try {
            withTimeoutOrNull(approvalTimeout) { pending.decision.await() }
        } finally {
            // One atomic decision: on timeout (or cancellation) this denies the order unless a
            // human's decide() completed it first; whichever complete() loses changes nothing.
            pending.decision.complete(false)
        }
        val approved = pending.decision.await()
        run.finishApproval(pending, approved)
        return approved
    }

    /** True only if this call decided the order; false when it was already decided or timed out. */
    fun decide(runId: String, approvalId: String, approved: Boolean): Boolean {
        val pending = runs[runId]?.pendingApproval(approvalId) ?: return false
        return pending.decision.complete(approved)
    }
}

fun step(type: String, vararg fields: Pair<String, String>): JsonObject = buildJsonObject {
    put("type", type)
    fields.forEach { (key, value) -> put(key, value) }
}

fun AgentEvent.toStep(): JsonObject = when (this) {
    is AgentEvent.Token -> step("token", "text" to text)
    is AgentEvent.ToolStarted -> buildJsonObject {
        put("type", "tool_started")
        put("id", id)
        put("name", name)
        put("arguments", arguments)
    }
    // The raw result goes to the model only; the browser gets a short summary.
    is AgentEvent.ToolFinished -> buildJsonObject {
        put("type", "tool_finished")
        put("id", id)
        put("name", name)
        put("outcome", outcome.name)
        put("isError", isError)
        put("resultChars", result.length)
    }
    is AgentEvent.Custom -> buildJsonObject {
        put("type", "custom")
        put("customType", type)
        put("payload", payload)
    }
    is AgentEvent.Completed -> buildJsonObject {
        put("type", "completed")
        put("text", text)
        put("finishReason", finishReason.name)
        putJsonObject("usage") {
            put("inputTokens", usage.inputTokens)
            put("outputTokens", usage.outputTokens)
        }
    }
}

fun reactAgent(model: ChatModel): Agent<RunContext> = createAgent<RunContext> {
    this.model = model
    systemPrompt = "You are a restaurant operations assistant. " +
        "Check sales with get_sales before ordering. " +
        "Creating a purchase order needs human approval."
    tools {
        readTool<SalesInput>("get_sales", "Get today's sales and stock signal for a store") { input ->
            "Store ${input.storeId}: sales up 18% today, chicken stock covers about one day."
        }
        writeTool<PurchaseOrderInput>(
            "create_purchase_order",
            "Create a purchase order; requires human approval",
            allow = { input, context ->
                when {
                    input.quantity !in 1..500 -> ToolDecision.Deny("quantity must be between 1 and 500")
                    !context.store.awaitApproval(context.runId, input) -> ToolDecision.Deny("a human declined the order")
                    else -> ToolDecision.Allow
                }
            },
            idempotencyKey = { input, context -> "${input.storeId}:${input.item}:${context.day}" },
        ) { input, _, key -> "Purchase order created: ${input.quantity} x ${input.item} for ${input.storeId} (key $key)." }
    }
    middleware {
        beforeModel { state, context ->
            context.store.get(context.runId)?.record(
                step("model_step", "messages" to state.messages.size.toString()),
            )
            state
        }
        afterModel { state, context ->
            val last = state.messages.lastOrNull()
            context.store.get(context.runId)?.record(
                step("model_responded", "detail" to (last?.toString()?.take(160) ?: "")),
            )
            state
        }
    }
}

fun offlineModel(message: String): ChatModel {
    val wantsOrder = listOf("order", "buy", "purchase", "restock").any { message.contains(it, ignoreCase = true) }
    if (!wantsOrder) {
        return FakeModel.ofSteps(
            FakeStep.replyChunks(
                "Offline demo model. ",
                "Ask me to check sales and order more chicken ",
                "to see tool steps and a human approval prompt.",
            ),
        )
    }
    return FakeModel.ofSteps(
        FakeStep.ToolCallStep(
            name = "get_sales",
            text = "Checking today's sales first. ",
            arguments = buildJsonObject { put("storeId", "taipei-1") },
        ),
        FakeStep.ToolCallStep(
            name = "create_purchase_order",
            text = "Sales are up and stock is low, so I will request approval to order. ",
            arguments = buildJsonObject {
                put("storeId", "taipei-1")
                put("item", "chicken")
                put("quantity", 40)
            },
        ),
        FakeStep.replyChunks(
            "Done. ",
            "The order step above shows whether a human approved it; ",
            "denied orders never execute.",
        ),
    )
}

/**
 * Picks each run's model. With `OPENAI_API_KEY` set, every run shares one OpenAI model, and
 * so one HTTP client, for the app's lifetime; [close] releases it when the app stops.
 */
class ModelSource(env: (String) -> String? = System::getenv) : AutoCloseable {
    private val openAiModel: OpenAiChatModel? = env("OPENAI_API_KEY")?.takeIf { it.isNotBlank() }?.let { apiKey ->
        OpenAiChatModel(
            model = env("OPENAI_MODEL") ?: "gpt-6-luna",
            apiKey = ApiKey(apiKey),
            api = if (env("KAIT_API") == "responses") OpenAiApi.Responses else OpenAiApi.ChatCompletions,
            reasoningEffort = "none",
        )
    }

    var isClosed: Boolean = false
        private set

    fun modelFor(message: String): ChatModel = openAiModel ?: offlineModel(message)

    override fun close() {
        isClosed = true
        openAiModel?.close()
    }
}

/** Server-Sent Events from the run's log; each event's `id` is its index, so a client resumes with `from = id + 1`. */
suspend fun ApplicationCall.streamEvents(run: RunState, from: Int) {
    respondTextWriter(ContentType.Text.EventStream) {
        var index = from.coerceAtLeast(0)
        run.events(index).collect { event ->
            write("id: ${index++}\ndata: $event\n\n")
            flush()
        }
    }
}

/** The `Host` header values a local server answers to; port 80 may be left out of the header. */
fun localHosts(port: Int): Set<String> {
    val names = listOf("localhost", "127.0.0.1", "[::1]")
    return (names.map { "$it:$port" } + if (port == 80) names else emptyList()).toSet()
}

/** `ALLOWED_HOSTS` (comma-separated `host:port` values) replaces the local default. */
fun allowedHosts(port: Int, override: String? = System.getenv("ALLOWED_HOSTS")): Set<String> =
    override?.split(',')?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }?.toSet()
        ?.takeIf { it.isNotEmpty() }
        ?: localHosts(port)

fun Application.reactChatModule(
    store: RunStore = RunStore(),
    allowedHosts: Set<String> = localHosts(8080),
    models: ModelSource = ModelSource(),
) {
    monitor.subscribe(ApplicationStopped) { models.close() }
    // Binding to 127.0.0.1 is not enough: a page on another site can point its own domain
    // at 127.0.0.1 (DNS rebinding). Its requests still carry that domain in `Host`.
    intercept(ApplicationCallPipeline.Plugins) {
        if (call.request.headers[HttpHeaders.Host]?.lowercase() !in allowedHosts) {
            call.respond(HttpStatusCode.Forbidden, "unexpected Host header")
            finish()
        }
    }
    routing {
        get("/") {
            val html = object {}.javaClass.getResourceAsStream("/index.html")!!.readBytes().decodeToString()
            call.respondText(html, ContentType.Text.Html)
        }
        post("/chat") {
            val body = Json.parseToJsonElement(call.receiveText()).jsonObject
            val message = body["message"]?.jsonPrimitive?.content ?: ""
            if (message.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, "message is required")
                return@post
            }
            val run = store.start(message) { reactAgent(models.modelFor(it)) }
            call.response.header(APPROVAL_TOKEN_HEADER, run.approvalToken)
            call.response.header(RUN_ID_HEADER, run.id)
            call.streamEvents(run, from = 0)
        }
        get("/runs/{id}/events") {
            val run = call.parameters["id"]?.let { store.get(it) }
            if (run == null) {
                call.respond(HttpStatusCode.NotFound, "run not found")
            } else {
                call.streamEvents(run, from = call.request.queryParameters["from"]?.toIntOrNull() ?: 0)
            }
        }
        get("/runs/{id}") {
            val run = call.parameters["id"]?.let { store.get(it) }
            if (run == null) {
                call.respond(HttpStatusCode.NotFound, "run not found")
            } else {
                call.respondText(run.snapshot().toString(), ContentType.Application.Json)
            }
        }
        post("/runs/{id}/approvals/{approvalId}") {
            val run = call.parameters["id"]?.let { store.get(it) }
            if (run == null || !run.acceptsApprovalToken(call.request.headers[APPROVAL_TOKEN_HEADER])) {
                call.respond(HttpStatusCode.Forbidden, "missing or wrong approval token")
                return@post
            }
            val body = call.receiveText()
            val approved = runCatching {
                Json.parseToJsonElement(body).jsonObject["approved"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            }.getOrNull()
            val approvalId = call.parameters["approvalId"] ?: ""
            when {
                approved == null -> call.respond(HttpStatusCode.BadRequest, "approved must be true or false")
                !store.decide(run.id, approvalId, approved) ->
                    call.respond(HttpStatusCode.Conflict, "this approval is unknown, already decided, or timed out")
                else -> call.respondText("""{"ok":true}""", ContentType.Application.Json)
            }
        }
    }
}

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    val host = System.getenv("HOST") ?: "127.0.0.1"
    println("ReAct chat example (local demo only): http://$host:$port")
    if (System.getenv("OPENAI_API_KEY").isNullOrBlank()) {
        println("OPENAI_API_KEY is not set: using the offline demo model.")
    }
    embeddedServer(CIO, port = port, host = host) {
        reactChatModule(allowedHosts = allowedHosts(port))
    }.start(wait = true)
}
