@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.records.LoggedStore
import dev.ryvn.kait.records.StoredBytesContract
import dev.ryvn.kait.records.kindOf
import dev.ryvn.kait.records.shown
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.time.Clock

/** [StoredBytesContract] over [InMemoryExecutionStore], whose content is read through the calls that applications have. */
class InMemoryStoredBytesTest : StoredBytesContract() {
    override fun open(clock: Clock): Storage {
        val store = InMemoryExecutionStore(clock = clock)
        return Storage(store) { runs, totals -> runs.flatMap { contentOf(store, it) } + totals.map { "total $it ${store.limitTotal(it)}" } }
    }

    private suspend fun contentOf(store: InMemoryExecutionStore, runId: String): List<String> {
        val stored = store.loadRun(runId) ?: return listOf("run $runId is gone")
        val steps = stored.steps.flatMap { step ->
            listOf(
                "step ${step.step.shown} ${kindOf(step)} at ${step.runVersion}", "  intent ${step.intent}", "  end ${step.end}",
                "  output ${store.stepOutput(runId, step.step)}",
            )
        }
        val record = store.runRecord(runId)
        return listOf("run $runId ${stored.run.status} version ${stored.run.version}", "state ${stored.run.state}") + steps +
            stored.approvals.map { "approval $it" } + "stop ${store.stopRequest(runId)}" + "lease ${store.leaseState(runId)?.first}" +
            (record - "events").map { (name, value) -> "record $name $value" } +
            record.getValue("events").jsonArray.map { "event ${LoggedStore.withoutDocument(it.jsonObject)}" }
    }
}
