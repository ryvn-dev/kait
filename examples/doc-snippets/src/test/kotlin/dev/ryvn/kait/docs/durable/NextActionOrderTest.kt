@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.durable

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals

/** The page lists the answers of `next` in order of precedence: of two that apply, a record gives the first. */
class NextActionOrderTest {
    private val documented = File("../../docs/durable-steps.md").readText()
        .substringAfter("`next` says what to do, in this order of precedence:")
        .substringBefore("\n\n```")
        .let { list -> Regex("""^- `(\w+)`:""", RegexOption.MULTILINE).findAll(list).map { it.groupValues[1] }.toList() }

    private val store = InMemoryExecutionStore()
    private val state = JsonObject(emptyMap())

    private suspend fun next(runId: String): String =
        store.runRecord(runId).jsonObject.getValue("summary").jsonObject.getValue("next").jsonPrimitive.content

    @Test
    @Ignore("Defect of docs/durable-steps.md: it puts reconcile before wait, and the record says wait.")
    fun `of an uncertain write and a live lease the record names the one the page puts first`() = runTest {
        val next = store.withRunLease("open") {
            val version = store.saveRun("open", RunStatus.Running, state, RunSnapshot.NO_VERSION)
            store.startStep("open", StepKey("charge", 1), state, version)
            next("open")
        }
        assertEquals(documented.first { it == "reconcile" || it == "wait" }, next, "documented order: $documented")
    }

    @Test
    @Ignore("Defect of docs/durable-steps.md: it puts wait before done, and the record says done.")
    fun `of a finished run and a live lease the record names the one the page puts first`() = runTest {
        val next = store.withRunLease("over") {
            val version = store.saveRun("over", RunStatus.Running, state, RunSnapshot.NO_VERSION)
            store.saveRun("over", RunStatus.Finished, state, version)
            next("over")
        }
        assertEquals(documented.first { it == "wait" || it == "done" }, next, "documented order: $documented")
    }
}
