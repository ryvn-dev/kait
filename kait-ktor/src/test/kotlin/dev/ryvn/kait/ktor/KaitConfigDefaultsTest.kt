package dev.ryvn.kait.ktor

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

class KaitConfigDefaultsTest {
    @Test
    fun `KaitConfig defaults require a principal and hide tool payloads`() {
        val config = KaitConfig()
        assertNull(config.agent)
        assertNull(config.principalId)
        assertEquals(15.seconds, config.heartbeatInterval)
        assertFalse(config.allowAnonymous)
        assertFalse(config.exposeToolPayloads)
    }

    @Test
    fun `setting agent and agentWithContext replace each other`() {
        val plain = createAgent { model = FakeModel.scripted("plain") }
        val typed = createAgent<String> { model = FakeModel.scripted("typed") }
        val config = KaitConfig()

        config.agent = plain
        assertSame(plain, config.agent)

        config.agentWithContext(typed) { "tenant" }
        assertNull(config.agent)

        config.agent = plain
        assertSame(plain, config.agent)

        config.agent = null
        assertNull(config.agent)
    }
}
