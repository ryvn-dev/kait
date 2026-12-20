package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class NonObjectStructuredOutputTest {

    @Test
    fun `structured String root fails with coded diagnostic not NPE`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("\"hello\"")
        }
        val error = assertFailsWith<KaitConfigurationException> {
            agent.invoke<String>("word")
        }
        assertEquals("KAIT-E207", error.code)
    }

    @Test
    fun `structured Int root fails with coded diagnostic not NPE`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("42")
        }
        val error = assertFailsWith<KaitConfigurationException> {
            agent.invoke<Int>("number")
        }
        assertEquals("KAIT-E207", error.code)
    }
}
