@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.delegation

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Turn
import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class DelegationTest {
    @Test
    fun `an order whose key expired after the reservation resumes and reserves once`() = runBlocking {
        val stock = Stock()
        val said = mutableListOf<String>()

        val turn = reserveAcrossAnExpiredKey(InMemoryExecutionStore(), stock, said::add)

        assertEquals("The warehouse says: Done: lamp is reserved.", assertIs<Turn.Completed>(turn).result.text)
        assertEquals(listOf("lamp (reserve:ann:lamp)"), stock.reservations)
        assertEquals(
            listOf(
                "stopped: KAIT-E301, status 401; reserved so far: [lamp (reserve:ann:lamp)]",
                "answer: The warehouse says: Done: lamp is reserved.",
                "reserved: [lamp (reserve:ann:lamp)]",
                "model requests: 5",
            ),
            said,
        )
    }
}
