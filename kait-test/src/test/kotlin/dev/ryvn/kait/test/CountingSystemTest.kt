@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class CountingSystemTest {
    private val system = CountingSystem()

    @Test
    fun `it counts every effect for its key and keeps the first answer`() = runTest {
        assertEquals("booked", system.act("room-1", "booked"))
        system.assertNoDuplicateEffects()
        assertEquals("booked again", system.act("room-1", "booked again"))
        assertEquals("done", system.act("room-2"))

        system.assertEffects("room-1", 2)
        system.assertEffects("room-2", 1)
        system.assertEffects("room-3", 0)
        assertEquals("booked", system.find("room-1"))
        assertNull(system.find("room-3"))
        assertEquals(listOf("room-1", "room-1", "room-2"), system.effects)
        assertEquals(system.effects, system.calls)
    }

    @Test
    fun `a wrong count fails with the key, both counts and what took effect`() = runTest {
        system.act("room-1")
        system.act("room-1")

        val count = assertFailsWith<AssertionError> { system.assertEffects("room-1", 1) }.message.orEmpty()
        val duplicate = assertFailsWith<AssertionError> { system.assertNoDuplicateEffects() }.message.orEmpty()
        val none = assertFailsWith<AssertionError> { CountingSystem().assertEffects("room-1", 1) }.message.orEmpty()

        assertEquals("Expected 1 effect for key \"room-1\", but there were 2. Effects in order: [\"room-1\", \"room-1\"].", count)
        assertTrue("\"room-1\" has 2" in duplicate, duplicate)
        assertTrue("Nothing took effect; the system was called 0 times." in none, none)
    }

    @Test
    fun `a failed call and a hanging call have no effect, a lost answer has one`() = runTest {
        val soldOut = ToolException("book", "sold out")
        system.failNext(soldOut)
        system.hangNext()
        system.loseNextAnswer()

        assertEquals(soldOut, assertFailsWith<ToolException> { system.act("room-1") })
        assertNull(withTimeoutOrNull(10.seconds) { system.act("room-1") })
        system.assertEffects("room-1", 0)
        assertFailsWith<IOException> { system.act("room-1", "booked") }
        system.assertEffects("room-1", 1)
        assertEquals("booked", system.find("room-1"))
        assertEquals("done", system.act("room-2"))
        assertEquals(listOf("room-1", "room-1", "room-1", "room-2"), system.calls)
    }

    @Test
    fun `a fault with a key waits for that key`() = runTest {
        system.failNext(ToolException("book", "sold out"), key = "room-2")

        assertEquals("done", system.act("room-1"))
        assertFailsWith<ToolException> { system.act("room-2") }
        assertEquals("done", system.act("room-2"))
    }

    @Test
    fun `concurrent calls are all counted`() = runBlocking {
        List(200) { index -> async(Dispatchers.Default) { system.act("key-${index % 10}") } }.awaitAll()

        repeat(10) { system.assertEffects("key-$it", 20) }
    }

    @Test
    fun `a blank key and a negative count are refused`() = runTest {
        assertFailsWith<IllegalArgumentException> { system.act(" ") }
        assertFailsWith<IllegalArgumentException> { system.assertEffects("room-1", -1) }
        assertEquals(emptyList(), system.calls)
    }
}
