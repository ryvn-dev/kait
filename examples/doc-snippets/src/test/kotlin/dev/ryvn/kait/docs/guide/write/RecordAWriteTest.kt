@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.write

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.WriteOutcome
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.recordedWrite
import dev.ryvn.kait.core.runScope
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours

/** What the application needs of the payment provider; in production a client of it, in a test the stand-in. */
interface Payments {
    suspend fun refund(order: String, cents: Long, idempotencyKey: String): String

    suspend fun find(idempotencyKey: String): String?
}

class RefundDesk(private val store: ExecutionStore, private val payments: Payments) {
    // region write
    suspend fun refund(order: String, cents: Long): WriteOutcome<String> =
        store.recordedWrite("refund-$order", "refund", boundTo = "$cents cents", find = { key -> payments.find(key) }) { key ->
            payments.refund(order, cents, idempotencyKey = key)
        }
    // endregion

    // region answer
    suspend fun answer(order: String, cents: Long): String = when (val outcome = refund(order, cents)) {
        is WriteOutcome.Done -> "Refunded, receipt ${outcome.value}."
        is WriteOutcome.NotDone -> outcome.forTheModel
        is WriteOutcome.Unknown -> outcome.forTheModel
    }
    // endregion

    // region settle
    suspend fun settle(order: String, receipt: String?) {
        val step = store.loadRun("refund-$order")?.outcomeUnknown?.singleOrNull()?.step ?: return
        if (receipt != null) store.reconcileCompleted("refund-$order", step, receipt)
        else store.reconcileFailed("refund-$order", step, "The bank has no such refund.")
    }
    // endregion

    // region recover
    suspend fun recover() {
        for (run in store.listResumableRuns(limit = 100)) {
            val open = store.loadRun(run.runId)?.outcomeUnknown?.singleOrNull() ?: continue
            val receipt = payments.find("${run.runId}:refund@${open.step.version}")
            checkNotNull(receipt) { "The outcome of ${run.runId} is not known since ${open.startedAt}." }
            store.reconcileCompleted(run.runId, open.step, receipt)
        }
    }
    // endregion
}

/** The parts of an order that are written to other systems. */
interface Warehouse {
    suspend fun reserve(order: String): String

    suspend fun ship(reservation: String): String
}

// region steps
suspend fun fulfil(store: ExecutionStore, warehouse: Warehouse, order: String): String {
    val parcel = store.runScope("order-$order") {
        val reservation = durableStep<String>("reserve", 1, boundTo = order) { warehouse.reserve(order) }
        durableStep<String>("ship", 1, boundTo = reservation) { warehouse.ship(reservation) }
    }
    store.finishRun("order-$order") // no step follows, so the store may prune the run
    return parcel
}
// endregion

class RecordAWriteTest {
    // region verify
    @Test
    fun `no refund is made twice`() = runTest {
        verifyWrites(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            app = { RefundDesk(store, payments(system)) },
            keyLifetime = 24.hours, // how long the bank drops a repeated key
        ) {
            call("refund") { it.refund("42", cents = 1900).orThrow() }
            call("the same request again") { it.refund("42", cents = 1900).orThrow() }
            recover { it.recover() }
        }
    }

    private fun WriteOutcome<String>.orThrow(): String = when (this) {
        is WriteOutcome.Done -> value
        is WriteOutcome.NotDone -> error(reason)
        is WriteOutcome.Unknown -> error("not known: $why")
    }
    // endregion

    private fun payments(system: CountingSystem) = object : Payments {
        override suspend fun refund(order: String, cents: Long, idempotencyKey: String): String = system.act(idempotencyKey, "R-7")

        override suspend fun find(idempotencyKey: String): String? = system.find(idempotencyKey)
    }

    private val store = InMemoryExecutionStore()
    private val system = CountingSystem()
    private val desk = RefundDesk(store, payments(system))

    @Test
    fun `the answer of each outcome`() = runTest {
        assertEquals("Refunded, receipt R-7.", desk.answer("42", 1900))
        assertEquals("This was not done. An earlier request with the same id was for something else.", desk.answer("42", 2900))
        system.failNext(ToolException("refund", "The order is closed."))
        assertEquals("This was not done: The order is closed.", desk.answer("43", 1900))
        system.failNext(IOException("reset"))
        assertEquals("It is not known whether this was done.", desk.answer("44", 1900))
        desk.settle("44", receipt = null)
        assertEquals("Refunded, receipt R-7.", desk.answer("44", 1900))
        assertEquals(listOf("refund-42:refund@1", "refund-44:refund@2"), system.effects)
        system.failNext(IOException("reset"))
        desk.answer("45", 1900)
        desk.settle("45", receipt = "R-8")
        assertEquals("Refunded, receipt R-8.", desk.answer("45", 1900))
        assertIs<WriteOutcome.Done<String>>(desk.refund("45", 1900))
        assertEquals(StepKey("refund", 1), store.loadRun("refund-45")!!.steps.single().step)
    }

    @Test
    fun `the steps of an order run one time each`() = runTest {
        val made = mutableListOf<String>()
        val warehouse = object : Warehouse {
            override suspend fun reserve(order: String) = "shelf of $order".also(made::add)

            override suspend fun ship(reservation: String) = "parcel from $reservation".also(made::add)
        }
        repeat(2) { assertEquals("parcel from shelf of 42", fulfil(store, warehouse, "42")) }
        assertEquals(listOf("shelf of 42", "parcel from shelf of 42"), made)
    }

    @Test
    fun `the Java block of the page is the code of RefundService`() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
        val page = File(root, "docs/guide/record-a-write.md").readText()
        val service = File(root, "examples/doc-snippets/src/test/java/dev/ryvn/kait/docs/guide/write/RefundService.java").readText()
        assertEquals(service.substringAfter("// region java\n").substringBefore("// endregion").trim(), page.substringAfter("```java\n").substringBefore("```").trim())
    }
}
