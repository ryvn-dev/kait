@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.approval

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.canonicalArgumentsHash
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import java.time.Clock
import java.time.Duration
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.sqlite.SQLiteDataSource

/** The business object a payout is about; [version] changes whenever the invoice changes. */
@Serializable
data class Invoice(val id: String, val payee: String, val amountUsd: Int, val version: String)

/** What the model proposes. It is checked against the invoice before anyone is asked to approve it. */
@Serializable
data class PayoutDraft(val invoiceId: String, val payee: String, val amountUsd: Int, val memo: String)

@Serializable
data class PayoutReceipt(val receiptId: String, val invoiceId: String, val amountUsd: Int, val idempotencyKey: String)

/** In-memory stand-in for a payment service that deduplicates by idempotency key. */
class Payouts {
    private val byKey = mutableMapOf<String, PayoutReceipt>()
    var paidCount: Int = 0
        private set

    fun payOnce(draft: PayoutDraft, key: String): PayoutReceipt =
        byKey.getOrPut(key) {
            paidCount++
            PayoutReceipt("receipt-$paidCount", draft.invoiceId, draft.amountUsd, key)
        }
}

sealed interface PayoutOutcome {
    data class Paid(val receipt: PayoutReceipt) : PayoutOutcome
    data class NotApproved(val state: ApprovalState) : PayoutOutcome
    data class Refused(val reason: String) : PayoutOutcome
}

/**
 * Propose, wait for a human decision, then pay exactly once, with every phase
 * recorded in [store] so a new process can pick the run up where the last one
 * stopped. [runId] is the identity of the whole payout: reuse it to resume,
 * never reuse it for a different payout.
 */
class DurablePayouts(
    private val agent: SimpleAgent,
    private val store: ExecutionStore,
    private val payouts: Payouts,
    private val clock: Clock = Clock.systemUTC(),
    private val approvalTtl: Duration = Duration.ofHours(1),
) {
    /**
     * Drafts the payout as a durable step and requests approval for exactly
     * that draft. Calling it again for the same [runId] returns the stored
     * draft without calling the model again and without a second approval.
     */
    suspend fun propose(runId: String, invoice: Invoice, principal: String, tenant: String): PayoutDraft {
        val draft = agent.runScope(store, runId) {
            durableStep<PayoutDraft>("draft-payout", 1) {
                val reply = model.complete(
                    "Draft a payout for invoice ${invoice.id}: pay ${invoice.amountUsd} USD to " +
                        "${invoice.payee}. Reply with JSON only: " +
                        """{"invoiceId":"${invoice.id}","payee":"${invoice.payee}",""" +
                        """"amountUsd":${invoice.amountUsd},"memo":"<short memo>"}""",
                ).message.text
                Json.decodeFromString<PayoutDraft>(reply).also { proposed ->
                    require(
                        proposed.invoiceId == invoice.id &&
                            proposed.payee == invoice.payee &&
                            proposed.amountUsd == invoice.amountUsd,
                    ) {
                        "model draft $proposed does not match invoice $invoice; " +
                            "nothing was sent for approval. Use a new run id for a corrected proposal."
                    }
                }
            }
        }
        val binding = binding(runId, draft, principal, tenant, invoice.version)
        val existing = store.loadApproval(runId, APPROVAL_ID)
        if (existing == null) {
            val version = store.loadRun(runId)?.run?.version
                ?: error("run '$runId' vanished after drafting; load it before requesting approval")
            store.requestApproval(APPROVAL_ID, binding, clock.instant().plus(approvalTtl), version)
        } else {
            require(existing.binding == binding) {
                "run '$runId' already has an approval for a different payout; " +
                    "use a new run id instead of changing what was approved"
            }
        }
        saveState(runId, RunStatus.Waiting, draft)
        return draft
    }

    /** The current approval record for [runId], or null before [propose]. */
    suspend fun approval(runId: String): ApprovalRecord? = store.loadApproval(runId, APPROVAL_ID)

    /** Records the human decision. The approver acts outside the run and needs no run version. */
    suspend fun decide(runId: String, approved: Boolean, decidedBy: String): ApprovalRecord? =
        store.decideApproval(runId, APPROVAL_ID, approved, decidedBy)

    /**
     * Pays only when the stored approval permits exactly this draft, principal,
     * tenant and invoice [domainVersion], and pays as a durable step, so a
     * repeated or resumed call returns the stored receipt instead of paying
     * again. Pending, denied and expired approvals pay nothing.
     */
    suspend fun execute(runId: String, principal: String, tenant: String, domainVersion: String): PayoutOutcome {
        val stored = store.loadRun(runId)
            ?: return PayoutOutcome.Refused("unknown run '$runId'; propose the payout first")
        val draft = runCatching {
            Json.decodeFromJsonElement(PayoutDraft.serializer(), stored.run.state)
        }.getOrNull() ?: return PayoutOutcome.Refused("run '$runId' has no draft; propose the payout first")
        val approval = store.loadApproval(runId, APPROVAL_ID)
            ?: return PayoutOutcome.Refused("run '$runId' has no approval; propose the payout first")
        if (!approval.permits(binding(runId, draft, principal, tenant, domainVersion), clock.instant())) {
            return if (approval.state == ApprovalState.Approved) {
                PayoutOutcome.Refused(
                    "the approval does not cover this draft, principal, tenant or invoice version; " +
                        "request a new approval on current data",
                )
            } else {
                PayoutOutcome.NotApproved(approval.state)
            }
        }
        val receipt = agent.runScope(store, runId) {
            durableStep<PayoutReceipt>("pay", 1) {
                payouts.payOnce(draft, key = runId)
            }
        }
        saveState(runId, RunStatus.Finished, draft)
        return PayoutOutcome.Paid(receipt)
    }

    private fun binding(
        runId: String,
        draft: PayoutDraft,
        principal: String,
        tenant: String,
        domainVersion: String,
    ): ApprovalBinding = ApprovalBinding(
        runId = runId,
        step = StepKey("pay", 1),
        toolName = "pay_invoice",
        argumentsHash = canonicalArgumentsHash(payoutArguments(draft)),
        principal = principal,
        tenant = tenant,
        domainVersion = domainVersion,
    )

    private suspend fun saveState(runId: String, status: RunStatus, draft: PayoutDraft) {
        val stored = store.loadRun(runId) ?: return
        if (stored.run.status == RunStatus.Finished) return
        val state = Json.encodeToJsonElement(PayoutDraft.serializer(), draft)
        if (stored.run.status == status && stored.run.state == state) return
        store.saveRun(runId, status, state, stored.run.version)
    }

    private companion object {
        const val APPROVAL_ID = "pay-approval"
    }
}

private fun payoutArguments(draft: PayoutDraft): JsonObject = buildJsonObject {
    put("invoiceId", draft.invoiceId)
    put("payee", draft.payee)
    put("amountUsd", draft.amountUsd)
    put("memo", draft.memo)
}

fun payoutAgent(chatModel: ChatModel): SimpleAgent = createAgent {
    model = chatModel
    systemPrompt = "You draft payout instructions as JSON. You never pay anything yourself."
}

/** Opens (creating if needed) the SQLite execution store at [path]. */
suspend fun openSqliteStore(path: String, clock: Clock = Clock.systemUTC()): JdbcExecutionStore {
    val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:$path" }
    return JdbcExecutionStore(dataSource, JdbcDialect.Sqlite, clock = clock).also { it.createSchema() }
}

fun modelFromEnvironment(): ChatModel {
    val apiKey = System.getenv("OPENAI_API_KEY")
    if (!apiKey.isNullOrBlank()) {
        return openAi(
            apiKey = apiKey,
            model = System.getenv("OPENAI_MODEL")?.takeIf { it.isNotBlank() } ?: "gpt-6-luna",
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
    val flow = DurablePayouts(payoutAgent(modelFromEnvironment()), openSqliteStore(dbPath), payouts)

    when (command) {
        "propose" -> println("draft=${flow.propose(runId, invoice, principal = "alice", tenant = "acme")}")
        "approve" -> println("approval=${flow.decide(runId, approved = true, decidedBy = "bob")}")
        "deny" -> println("approval=${flow.decide(runId, approved = false, decidedBy = "bob")}")
        "execute" -> println(
            "outcome=${flow.execute(runId, principal = "alice", tenant = "acme", domainVersion = invoice.version)} " +
                "paid=${payouts.paidCount}",
        )
        "demo" -> {
            println("draft=${flow.propose(runId, invoice, principal = "alice", tenant = "acme")}")
            println("before decision: ${flow.execute(runId, "alice", "acme", invoice.version)} paid=${payouts.paidCount}")
            if (flow.approval(runId)?.state == ApprovalState.Pending) {
                println("approval=${flow.decide(runId, approved = true, decidedBy = "bob")}")
            }
            println("outcome=${flow.execute(runId, "alice", "acme", invoice.version)} paid=${payouts.paidCount}")
            println("again: ${flow.execute(runId, "alice", "acme", invoice.version)} paid=${payouts.paidCount}")
        }
        else -> println("usage: propose | approve | deny | execute | demo   (db: $dbPath, delete it to reset)")
    }
}
