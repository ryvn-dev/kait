@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.ToolApproval
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.released.Desk
import dev.ryvn.kait.released.Outside
import dev.ryvn.kait.released.Price
import dev.ryvn.kait.released.Stops
import dev.ryvn.kait.released.Worker
import dev.ryvn.kait.runScope
import dev.ryvn.kait.strategies.readChildren
import dev.ryvn.kait.test.FakeModel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A [Worker] process of this build whose application already uses what the released version does not have. */
internal object NewestWorker {
    @JvmStatic
    fun main(args: Array<String>) = Worker.serve(args, desk = ::NewestDesk)
}

/** A [Desk] that asks about a payment once all of the turn's payments come to more than [Desk.SMALL], and can take a read step. */
private class NewestDesk(store: RunLeases, conversations: ConversationStore, outside: Outside, worker: String, stops: Stops) :
    Desk(store, conversations, outside, worker, stops) {

    override fun ToolsBuilder<String>.approvalOfPayments(): ToolApproval<Price, String> = requireApproval(
        principal = { _, principal -> principal },
        tenant = { _, _ -> TENANT },
        domainVersion = { price, _ -> "price@${price.amount}" },
        approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
        expiresIn = APPROVAL_LIFE,
        because = { price, earlier -> "${total(price, earlier)} in total" },
        onlyWhen = { price, _, earlier -> total(price, earlier) > SMALL },
    )

    private fun total(price: Price, earlier: List<Price>): Int = earlier.sumOf { it.amount } + price.amount

    /** A read step under the id, the version and the input of the durable step that [Worker] takes in a "scope". */
    override suspend fun does(what: String, runId: String): JsonObject {
        if (what == "readChildren") return readChildren(runId)
        if (what != "readStep") return super.does(what, runId)
        val read = createAgent { model = FakeModel(emptyList()) }.runScope(store, runId) {
            readStep<String>("reserve", 1, boundTo = "a") { "3 of a left" }
        }
        return buildJsonObject { put("read", read) }
    }

    /** Two branches under the id of that durable step: their rows are `reserve/x@1` and `reserve/y@1`, the kept keys `reserve@1`. */
    private suspend fun readChildren(runId: String): JsonObject {
        var asked = 0
        val kept = createAgent { model = FakeModel(emptyList()) }.runScope(store, runId) {
            readChildren<String>(
                "reserve", 1, boundTo = "a",
                "x" to { asked++; "3 of a at x" },
                "y" to { asked++; "1 of a at y" },
            )
        }
        return buildJsonObject {
            put("kept", kept.entries.joinToString { "${it.key}: ${it.value}" })
            put("asked", asked)
        }
    }
}
