package dev.ryvn.kait.core

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.test.FakeModel
import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** An agent of `createAgent` is freed once the application lets go of it, also when what it is built from refers back to it. */
class CreateAgentIsFreedTest {
    /** What an application often writes: a class that owns its agent, and a model or tool of that agent that calls the class. */
    private class Owner {
        val agent: SimpleAgent = createAgent { model = FakeModel { ModelResponse(Message.Assistant(greeting())) } }

        fun greeting(): String = "hello"
    }

    @Test
    fun `an agent whose model refers back to its owner is freed with the owner`() {
        val owners = List(50) {
            val owner = Owner()
            assertNotNull(simpleAgentDelegate(owner.agent), "a parent can still run it as a child while it is in use")
            WeakReference(owner)
        }

        val deadline = System.nanoTime() + 10_000_000_000
        while (owners.any { it.get() != null } && System.nanoTime() < deadline) {
            System.gc()
            Thread.sleep(50)
        }

        assertEquals(0, owners.count { it.get() != null }, "owners still held after nobody refers to them, of ${owners.size}")
    }
}
