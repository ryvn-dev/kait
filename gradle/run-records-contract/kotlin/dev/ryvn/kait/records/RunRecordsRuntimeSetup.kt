package dev.ryvn.kait.records

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.retryMiddleware
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

@Serializable
data class RecordedLookup(val city: String)

@Serializable
data class RecordedBooking(val hotel: String)

/** The storage a contract of what the runtime records runs on; each store's test gives it. */
@OptIn(ExperimentalKaitApi::class)
interface RuntimeStores {
    /** A store over new, empty storage. */
    fun runtimeStore(): RunRecords

    /** Another store over the storage of the last [runtimeStore], as a restarted process opens it. */
    fun reopenedStore(): RunRecords

    /** Fills the record of [runId] with events until [room] more fit. */
    suspend fun fillRecord(runId: String, room: Int)

    fun disposeRuntime() {}
}

/** The agent the contracts of what the runtime records run, which finds and books a hotel, and how they read a record. */
@OptIn(ExperimentalKaitApi::class)
abstract class RunRecordsRuntimeSetup : RuntimeStores {
    @AfterEach
    fun disposeRuntimeStores() = disposeRuntime()

    protected val owner = TurnOwner(principal = "sam", tenant = "acme")
    protected val lookups = AtomicInteger()
    protected val bookings = AtomicInteger()

    protected fun events(record: JsonObject): List<JsonObject> = record["events"]!!.jsonArray.map { it.jsonObject }

    protected fun kinds(record: JsonObject): List<String> = events(record).map { it["kind"]!!.jsonPrimitive.content }

    protected fun summary(record: JsonObject): JsonObject = record["summary"]!!.jsonObject

    protected fun text(event: JsonObject, field: String): String? = event[field]?.jsonPrimitive?.content

    protected fun moves(record: JsonObject): List<String> =
        events(record).filter { text(it, "kind") == "tool.moved" }.map { "${text(it, "from")} ${text(it, "event")} ${text(it, "to")}" }

    protected fun agent(
        store: RunRecords,
        model: ChatModel,
        lookupFails: Int = 0,
        lookupWait: kotlin.time.Duration = 1.milliseconds,
        holdBooking: CompletableDeferred<Unit>? = null,
        approve: Boolean = true,
        expiresIn: kotlin.time.Duration = 30.minutes,
        substitute: Boolean = false,
        names: Pair<String, String> = "find_hotel" to "book_hotel",
        errorText: String = "busy",
        ending: suspend () -> Unit = {},
    ): Agent<Unit> = createAgent<Unit> {
        this.model = model
        executionStore = store
        middleware {
            use(retryMiddleware(maxRetries = 1, initialBackoff = 1.milliseconds))
            if (substitute) wrapToolCall { request, handler -> if (request.name == names.second) ToolResult(request.call.id, "answered") else handler(request) }
        }
        tools {
            readTool<RecordedLookup>(
                names.first, "Finds a hotel.",
                retry = ToolRetryPolicy.Transient(maxAttempts = 2, initialBackoff = lookupWait),
            ) { lookup ->
                if (lookups.incrementAndGet() <= lookupFails) throw IllegalStateException(errorText)
                ending()
                "Grand in ${lookup.city}"
            }
            val book: suspend (RecordedBooking, Unit, String) -> String = { booking, _, _ ->
                bookings.incrementAndGet()
                holdBooking?.await()
                ending()
                "booked ${booking.hotel}"
            }
            if (approve) {
                writeTool<RecordedBooking>(
                    names.second, "Books the hotel.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { booking, _ -> "book:${booking.hotel}" },
                    approval = requireApproval(
                        principal = { _, _ -> owner.principal },
                        tenant = { _, _ -> owner.tenant },
                        domainVersion = { _, _ -> "rates@1" },
                        approvers = { _, by -> by.startsWith("manager") },
                        expiresIn = expiresIn,
                    ),
                    handler = book,
                )
            } else {
                writeTool<RecordedBooking>(
                    names.second, "Books the hotel.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { booking, _ -> "book:${booking.hotel}" },
                    handler = book,
                )
            }
        }
    }

    protected fun lookup(city: String = "Oslo") = FakeStep.toolCall("find_hotel", buildJsonObject { put("city", city) })

    protected fun book(hotel: String = "Grand") = FakeStep.toolCall("book_hotel", buildJsonObject { put("hotel", hotel) })

    protected suspend fun approvedTurn(agent: Agent<Unit>, runId: String, message: String = "Book the Grand", by: String = "manager-ann"): Turn {
        val paused = agent.start(message, Unit, runId, owner = owner) as Turn.AwaitingApproval
        return agent.resume(runId, Unit, owner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = by))
    }
}
