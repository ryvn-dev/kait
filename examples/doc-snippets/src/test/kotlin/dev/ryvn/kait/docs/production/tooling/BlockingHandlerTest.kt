package dev.ryvn.kait.docs.production.tooling

import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class BlockingHandlerTest {
    @Test
    fun `cancelling the run interrupts the blocking call and starts nothing after it`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        var interrupted = false
        val ledger = object : Ledger {
            override fun isOpen(invoiceId: String) = true
            override fun book(invoiceId: String, idempotencyKey: String): String {
                entered.complete(Unit)
                try {
                    Thread.sleep(60_000)
                } catch (e: InterruptedException) {
                    interrupted = true
                    throw e
                }
                return "booked"
            }
        }
        val asked = FakeModel.ofSteps(
            FakeStep.toolCall("book_invoice", buildJsonObject { put("id", "i-1") }), FakeStep.reply("Booked."),
        )

        val run = launch(Dispatchers.Default) { invoiceAgent(asked, ledger).invoke("Book i-1") }
        withTimeout(30.seconds) {
            entered.await()
            run.cancelAndJoin()
        }

        assertTrue(interrupted)
        assertEquals(1, asked.requests.size)
    }
}
