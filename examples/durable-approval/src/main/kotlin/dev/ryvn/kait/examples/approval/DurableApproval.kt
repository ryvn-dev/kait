@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.approval

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.runScope
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import java.time.Clock
import java.time.Duration
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import org.sqlite.SQLiteDataSource
import kotlin.time.Duration.Companion.hours

/** The business object a payout is about; [version] changes whenever the invoice changes. */
@Serializable
data class Invoice(val id: String, val payee: String, val amountUsd: Int, val version: String)

/** What the model proposes. It is checked against the invoice before anyone is asked to approve it. */
@Serializable
data class PayoutDraft(val invoiceId: String, val payee: String, val amountUsd: Int, val memo: String)

/** Who asks for a payout, for which tenant, and the version of the invoice they saw. */
class PayoutRequest(val principal: String, val tenant: String, val invoiceVersion: String)

@Serializable
data class PayoutReceipt(val receiptId: String, val invoiceId: String, val amountUsd: Int, val idempotencyKey: String)

/** What the write tool needs of the payment service; in production a client of it. */
interface PaymentService {
    suspend fun payOnce(draft: PayoutDraft, key: String): PayoutReceipt
}

/** In-memory stand-in for a payment service that deduplicates by idempotency key. */
class Payouts : PaymentService {
    private val byKey = mutableMapOf<String, PayoutReceipt>()
    var paidCount: Int = 0
        private set

    override suspend fun payOnce(draft: PayoutDraft, key: String): PayoutReceipt =
        byKey.getOrPut(key) {
            paidCount++
            PayoutReceipt("receipt-$paidCount", draft.invoiceId, draft.amountUsd, key)
        }
}

/** What [DurablePayouts.execute] came to. Read it with a `when` without `else`: a case added later is then a compile error. */
sealed interface PayoutOutcome {
    data class Paid(val receipt: PayoutReceipt) : PayoutOutcome
    data class NotApproved(val state: ApprovalState) : PayoutOutcome

    /** Nothing was paid, and [reason] says why. */
    data class Refused(val reason: String) : PayoutOutcome

    /** The payment may have been made. Ask the payment service by the idempotency key in [reason] before anything else. */
    data class OutcomeUnknown(val reason: String) : PayoutOutcome
}

/** Who may approve a payout: anyone but the principal who asked for it. */
val notTheRequester: suspend (ApprovalRecord, String) -> Boolean =
    { approval, decidedBy -> decidedBy != approval.binding.principal }

/**
 * Propose, wait for a human decision, then pay exactly once, with every phase
 * recorded in [store] so a new process can pick the run up where the last one
 * stopped. [runId] is the identity of the whole payout: reuse it to resume,
 * never reuse it for a different payout.
 */
class DurablePayouts(
    private val agent: Agent<PayoutRequest>,
    private val store: ExecutionStore,
    private val clock: Clock = Clock.systemUTC(),
    private val approvalTtl: Duration = Duration.ofHours(1),
) {
    /**
     * Drafts the payout as a durable step bound to [invoice] and requests
     * approval for exactly that draft. Calling it again for the same [runId]
     * and invoice returns the stored draft without calling the model again and
     * without a second approval; another invoice on the same [runId] throws
     * KAIT-E133.
     */
    suspend fun propose(runId: String, invoice: Invoice, principal: String, tenant: String): PayoutDraft {
        val request = PayoutRequest(principal, tenant, invoice.version)
        val draft = agent.runScope(store, runId, request) {
            durableStep<PayoutDraft>("draft-payout", 1, boundTo = Json.encodeToJsonElement(invoice)) {
                val prompt = "Draft a payout for invoice ${invoice.id}: pay ${invoice.amountUsd} USD to " +
                    "${invoice.payee}. Reply with JSON only: " +
                    """{"invoiceId":"${invoice.id}","payee":"${invoice.payee}",""" +
                    """"amountUsd":${invoice.amountUsd},"memo":"<short memo>"}"""
                val reply = model.complete(ModelPortRequest(listOf(Message.User(prompt)))).message.text
                Json.decodeFromString<PayoutDraft>(reply).also { proposed ->
                    val matches = proposed.invoiceId == invoice.id &&
                        proposed.payee == invoice.payee &&
                        proposed.amountUsd == invoice.amountUsd
                    // ToolException says nothing took effect, so the step is recorded failed and not left open.
                    if (!matches) {
                        throw ToolException(
                            "draft-payout",
                            "The model's draft does not match invoice ${invoice.id}; nothing was sent for approval. " +
                                "Use a new run id for a corrected proposal.",
                        )
                    }
                }
            }
        }
        val existing = approval(runId)
        if (existing == null) {
            agent.runScope(store, runId, request) {
                callAfterApproval(
                    id = "pay",
                    version = 1,
                    toolName = "pay_invoice",
                    arguments = payoutArguments(draft),
                    principal = principal,
                    tenant = tenant,
                    domainVersion = invoice.version,
                    expiresAt = clock.instant().plus(approvalTtl),
                    approvers = notTheRequester,
                )
            }
        } else {
            require(
                existing.binding.principal == principal && existing.binding.tenant == tenant &&
                    existing.binding.domainVersion == invoice.version,
            ) {
                "run '$runId' already has an approval for a different payout; " +
                    "use a new run id instead of changing what was approved"
            }
        }
        return draft
    }

    /** The current approval record for [runId], or null before [propose]. */
    suspend fun approval(runId: String): ApprovalRecord? =
        store.loadRun(runId)?.approvals?.firstOrNull { it.binding.step.id == "pay" }

    /** Records the human decision, refused for the requester. The approver acts outside the run and needs no run version. */
    suspend fun decide(runId: String, approved: Boolean, decidedBy: String): ApprovalRecord? =
        approval(runId)?.let { store.decideApproval(runId, it.approvalId, approved, decidedBy, notTheRequester) }

    /**
     * Pays only when the stored approval permits exactly the draft for
     * [invoice], principal, tenant and invoice version, and pays as a durable
     * step, so a repeated or resumed call returns the stored receipt instead
     * of paying again. Pending, denied and expired approvals pay nothing.
     * After [PayoutOutcome.OutcomeUnknown] the `pay` step stays started: every
     * later call throws KAIT-E126 and pays nothing until someone records what
     * the payment service says about it.
     */
    suspend fun execute(runId: String, invoice: Invoice, principal: String, tenant: String): PayoutOutcome {
        val domainVersion = invoice.version
        val stored = store.loadRun(runId)
            ?: return PayoutOutcome.Refused("unknown run '$runId'; propose the payout first")
        if (stored.steps.none { it.step.id == "draft-payout" }) {
            return PayoutOutcome.Refused("run '$runId' has no draft; propose the payout first")
        }
        val approval = approval(runId)
            ?: return PayoutOutcome.Refused("run '$runId' has no approval; propose the payout first")
        if (approval.state == ApprovalState.Approved &&
            (approval.binding.principal != principal || approval.binding.tenant != tenant ||
                approval.binding.domainVersion != domainVersion)
        ) {
            return PayoutOutcome.Refused(
                "the approval does not cover this draft, principal, tenant or invoice version; " +
                    "request a new approval on current data",
            )
        }
        if (approval.state == ApprovalState.Expired ||
            (approval.state == ApprovalState.Pending && !clock.instant().isBefore(approval.expiresAt))
        ) {
            return PayoutOutcome.NotApproved(ApprovalState.Expired)
        }
        val request = PayoutRequest(principal, tenant, domainVersion)
        val draft = agent.runScope(store, runId, request) {
            durableStep<PayoutDraft>("draft-payout", 1, boundTo = Json.encodeToJsonElement(invoice)) {
                error("run '$runId' has no stored draft; propose the payout first")
            }
        }
        val call = agent.runScope(store, runId, request) {
            callAfterApproval(
                id = "pay",
                version = 1,
                toolName = "pay_invoice",
                arguments = payoutArguments(draft),
                principal = principal,
                tenant = tenant,
                domainVersion = domainVersion,
                expiresAt = clock.instant().plus(approvalTtl),
                approvers = notTheRequester,
            )
        }
        return when (call) {
            is ApprovalCall.Waiting -> PayoutOutcome.NotApproved(ApprovalState.Pending)
            is ApprovalCall.Done -> when (call.result.outcome) {
                ToolCallOutcome.Completed ->
                    PayoutOutcome.Paid(Json.decodeFromString<PayoutReceipt>(call.result.text))
                ToolCallOutcome.Rejected -> PayoutOutcome.NotApproved(ApprovalState.Denied)
                // A write ends Failed only when nothing took effect; any other error of its handler ends Unknown.
                ToolCallOutcome.Failed -> PayoutOutcome.Refused(call.result.text)
                // Cancelled says that the call ended early, not that nothing was paid.
                ToolCallOutcome.Unknown, ToolCallOutcome.Cancelled ->
                    PayoutOutcome.OutcomeUnknown("the payment may have been made: ${call.result.text}")
            }
            is ApprovalCall.Unknown -> PayoutOutcome.OutcomeUnknown("the payment may have been made: ask by key ${call.unknown.key}")
        }
    }

}

private fun payoutArguments(draft: PayoutDraft): JsonObject = buildJsonObject {
    put("invoiceId", draft.invoiceId)
    put("payee", draft.payee)
    put("amountUsd", draft.amountUsd)
    put("memo", draft.memo)
}

/** The tool is declared with `requireApproval`, so a model that calls it by itself pays nothing. */
fun payoutAgent(chatModel: ChatModel, payouts: PaymentService, store: ExecutionStore): Agent<PayoutRequest> =
    createAgent<PayoutRequest> {
        model = chatModel
        executionStore = store
        systemPrompt = "You draft payout instructions as JSON. You never pay anything yourself."
        tools {
            writeTool<PayoutDraft>(
                "pay_invoice",
                "Pay an approved invoice payout",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { draft, _ -> "payout:${draft.invoiceId}" },
                approval = requireApproval(
                    principal = { _, request -> request.principal },
                    tenant = { _, request -> request.tenant },
                    domainVersion = { _, request -> request.invoiceVersion },
                    approvers = notTheRequester,
                    expiresIn = 1.hours,
                ),
            ) { draft, _, idempotencyKey ->
                Json.encodeToString(PayoutReceipt.serializer(), payouts.payOnce(draft, idempotencyKey))
            }
        }
    }

/** Opens (creating if needed) the SQLite execution store at [path]. */
suspend fun openSqliteStore(path: String, clock: Clock = Clock.systemUTC()): JdbcExecutionStore {
    val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:$path" }
    return JdbcExecutionStore(dataSource, JdbcDialect.Sqlite, clock = clock).also { it.createSchema() }
}

fun modelFromEnvironment(): ChatModel {
    val apiKey = ApiKey.fromEnv()
    if (apiKey != null) {
        return openAi(
            model = System.getenv("OPENAI_MODEL")?.takeIf { it.isNotBlank() } ?: "gpt-6-luna",
            apiKey = apiKey,
            reasoningEffort = "none",
        )
    }
    println("OPENAI_API_KEY is not set: using a scripted FakeModel.")
    return FakeModel.scripted(
        """{"invoiceId":"invoice-42","payee":"Acme Supplies","amountUsd":1200,"memo":"Pay invoice-42"}""",
    )
}

suspend fun main(args: Array<String>) {
    val command = args.firstOrNull() ?: "demo"
    val dbPath = System.getenv("KAIT_EXAMPLE_DB") ?: "durable-approval.db"
    val runId = "payout-invoice-42"
    val invoice = Invoice(id = "invoice-42", payee = "Acme Supplies", amountUsd = 1200, version = "v1")
    val payouts = Payouts()
    val store = openSqliteStore(dbPath)
    val flow = DurablePayouts(payoutAgent(modelFromEnvironment(), payouts, store), store)

    when (command) {
        "propose" -> println("draft=${flow.propose(runId, invoice, principal = "alice", tenant = "acme")}")
        "approve" -> println("approval=${flow.decide(runId, approved = true, decidedBy = "bob")}")
        "deny" -> println("approval=${flow.decide(runId, approved = false, decidedBy = "bob")}")
        "execute" -> println(
            "outcome=${flow.execute(runId, invoice, principal = "alice", tenant = "acme")} " +
                "paid=${payouts.paidCount}",
        )
        "demo" -> {
            println("draft=${flow.propose(runId, invoice, principal = "alice", tenant = "acme")}")
            println("before decision: ${flow.execute(runId, invoice, "alice", "acme")} paid=${payouts.paidCount}")
            if (flow.approval(runId)?.state == ApprovalState.Pending) {
                println("approval=${flow.decide(runId, approved = true, decidedBy = "bob")}")
            }
            println("outcome=${flow.execute(runId, invoice, "alice", "acme")} paid=${payouts.paidCount}")
            println("again: ${flow.execute(runId, invoice, "alice", "acme")} paid=${payouts.paidCount}")
        }
        else -> println("usage: propose | approve | deny | execute | demo   (db: $dbPath, delete it to reset)")
    }
}
