@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunRegistry
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration

/** Every install and route registration error of kait-ktor is a KaitConfigurationException with KAIT-E226. */
class RegistrationErrorCodeTest {
    private fun assertE226(error: Throwable?, fix: String) {
        val coded = assertIs<KaitConfigurationException>(error, error.toString())
        assertEquals("KAIT-E226", coded.code)
        assertTrue(fix in coded.message.orEmpty(), coded.message)
    }

    @Test
    fun `an install(Kait) setting out of range is KAIT-E226`() {
        val settings = listOf<Pair<KaitConfig.() -> Unit, String>>(
            { c: KaitConfig -> c.heartbeatInterval = Duration.ZERO } to "heartbeatInterval",
            { c: KaitConfig -> c.maxRequestBytes = 0 } to "maxRequestBytes",
            { c: KaitConfig -> c.maxMessageChars = 0 } to "maxMessageChars",
        )
        for ((configure, fix) in settings) {
            val error = runCatching {
                testApplication {
                    application { install(Kait) { principalId = { "alice" }; configure() } }
                    startApplication()
                }
            }.exceptionOrNull()
            assertE226(error, fix)
        }
    }

    @Test
    fun `kaitAgent without the plugin, an agent or a principal resolver, or with a bad path, is KAIT-E226`() = testApplication {
        application {
            assertE226(runCatching { routing { kaitAgent("/chat") } }.exceptionOrNull(), "install(Kait)")
            install(Kait) { agent = createAgent { model = FakeModel.scripted("hi") } }
            assertE226(runCatching { routing { kaitAgent("/chat") } }.exceptionOrNull(), "principalId")
        }
    }

    @Test
    fun `kaitAgent with no agent or a path without a slash is KAIT-E226`() = testApplication {
        application {
            install(Kait) { principalId = { "alice" } }
            assertE226(runCatching { routing { kaitAgent("/chat") } }.exceptionOrNull(), "agentWithContext")
            val agent = createAgent { model = FakeModel.scripted("hi") }
            assertE226(runCatching { routing { kaitAgent(agent, "chat") } }.exceptionOrNull(), "\"/chat\"")
        }
    }

    @Test
    fun `kaitRuns and kaitTurns registration errors are KAIT-E226`() = testApplication {
        application {
            val agent = createAgent<Unit> { model = FakeModel.scripted("hi") }
            val runs = RunRegistry(agent, this)
            assertE226(runCatching { routing { kaitRuns(runs, context = { }) } }.exceptionOrNull(), "install(Kait)")
            install(Kait) { allowAnonymous = true }
            assertE226(runCatching { routing { kaitRuns(runs, context = { }, path = "runs") } }.exceptionOrNull(), "\"/runs\"")
            assertE226(runCatching { routing { kaitTurns(agent, context = { }) } }.exceptionOrNull(), "principalId")
        }
    }

    @Test
    fun `kaitTurns with the same path for turns and approvals is KAIT-E226`() = testApplication {
        application {
            install(Kait) { principalId = { "alice" } }
            val agent = createAgent<Unit> { model = FakeModel.scripted("hi") }
            val error = runCatching {
                routing { kaitTurns(agent, context = { }, path = "/same", approvalsPath = "/same") }
            }.exceptionOrNull()
            assertE226(error, "approvalsPath")
        }
    }

    @Test
    fun `request-time id helpers keep IllegalArgumentException for a blank argument`() {
        assertFailsWith<IllegalArgumentException> { conversationIdFor(" ", "c1") }
        assertFailsWith<IllegalArgumentException> { runIdFor("42", " ") }
    }
}
