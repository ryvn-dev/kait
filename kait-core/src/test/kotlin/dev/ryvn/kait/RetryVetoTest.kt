@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.security.cert.CertificateException
import java.util.concurrent.ExecutionException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class VetoLookup(val item: String)

/** Failures that another attempt cannot fix are never retried, by the model retry or by a tool's Transient policy. */
class RetryVetoTest {
    private fun vetoes(): Map<String, () -> Throwable> = mapOf(
        "protocol" to { ProtocolException("bad chunked encoding") },
        "peer unverified" to { SSLPeerUnverifiedException("peer not authenticated") },
        "handshake over a certificate" to { SSLHandshakeException("handshake failed").apply { initCause(CertificateException("expired")) } },
        "certificate" to { CertificateException("untrusted root") },
        "interrupted I/O" to { InterruptedIOException("read interrupted") },
        "interrupted channel" to { ClosedByInterruptException() },
        "interrupted thread" to { InterruptedException("sleep interrupted") },
    )

    private fun nested(error: Throwable): Throwable = IllegalStateException("wrapped", IOException("transport", error))

    private suspend fun TestScope.modelAttempts(failure: Throwable): Pair<Int, Long> {
        var attempts = 0
        val agent = createAgent {
            model = FakeModel {
                attempts++
                throw failure
            }
        }
        val started = testScheduler.currentTime
        assertFailsWith<ProviderException> { agent.invoke("go") }
        return attempts to testScheduler.currentTime - started
    }

    @Test
    fun `veto - a provider failure caused by a protocol, certificate or interrupted I O failure makes one attempt and no wait`() = runTest {
        for ((name, veto) in vetoes()) {
            for (cause in listOf(veto(), nested(veto()))) {
                val (attempts, waited) = modelAttempts(ProviderException(null, "could not reach the provider", cause))
                assertEquals(1, attempts, "$name as ${cause::class.simpleName}")
                assertEquals(0L, waited, "$name as ${cause::class.simpleName}")
            }
        }
    }

    @Test
    fun `veto - a 503 after the model streamed a visible token makes one attempt and no wait`() = runTest {
        var calls = 0
        val model = object : ChatModel {
            override suspend fun complete(request: ModelRequest): ModelResponse = error("unused")

            override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                calls++
                emit(ModelChunk(textDelta = "Hel"))
                throw providerFailure(503, "overloaded", Duration.ZERO)
            }
        }
        val started = testScheduler.currentTime
        val error = assertFailsWith<ProviderException> { createAgent { this.model = model }.stream("hi").toList() }
        assertEquals(503, error.statusCode)
        assertEquals(1, calls)
        assertEquals(0L, testScheduler.currentTime - started)
    }

    @Test
    fun `a socket timeout and a handshake failure without a certificate cause are still retried`() = runTest {
        for (cause in listOf(SocketTimeoutException("read timed out"), SSLHandshakeException("connection reset during handshake"))) {
            val (attempts, _) = modelAttempts(ProviderException(null, "could not reach the provider", cause))
            assertEquals(4, attempts, cause.toString())
        }
    }

    private fun lookupAgent(handler: () -> String): SimpleAgent = createAgent {
        model = FakeModel.ofSteps(FakeStep.toolCall("lookup", buildJsonObject { put("item", "a") }), FakeStep.reply("done"))
        maxRetries = 0
        tools {
            readTool<VetoLookup>("lookup", "Lookup", retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.seconds)) {
                handler()
            }
        }
    }

    private suspend fun TestScope.toolAttempts(failure: () -> Throwable): Pair<Int, Long> {
        var attempts = 0
        val agent = lookupAgent {
            attempts++
            throw failure()
        }
        val started = testScheduler.currentTime
        val output = agent.invoke("go").messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError, output.text)
        return attempts to testScheduler.currentTime - started
    }

    @Test
    fun `veto - a tool attempt that failed on a protocol, certificate or interrupted I O failure is not retried`() = runTest {
        for ((name, veto) in vetoes()) {
            val shapes = listOf<() -> Throwable>(veto, { nested(veto()) }, { ToolException("lookup", "lookup failed", veto()) })
            for (shape in shapes) {
                val (attempts, waited) = toolAttempts(shape)
                assertEquals(1, attempts, name)
                assertEquals(0L, waited, name)
            }
        }
    }

    @Test
    fun `veto - a tool attempt that ended because its thread was interrupted is not retried`() = runTest {
        val (attempts, waited) = toolAttempts { InterruptedException("sleep interrupted") }
        assertEquals(1, attempts)
        assertEquals(0L, waited)
    }

    @Test
    fun `veto - a write whose thread was interrupted is called once and its outcome stays unknown`() = runTest {
        val interruptions = listOf<() -> Throwable>(
            { InterruptedException("sleep interrupted") },
            { ExecutionException(InterruptedException("get interrupted")) },
            { ToolException("pay", "nothing was sent", InterruptedException("sleep interrupted")) },
        )
        for (interruption in interruptions) {
            var attempts = 0
            val agent = createAgent {
                model = FakeModel.ofSteps(FakeStep.toolCall("pay", buildJsonObject { put("item", "a") }), FakeStep.reply("done"))
                maxRetries = 0
                tools {
                    writeTool<VetoLookup>(
                        "pay", "Pay",
                        allow = { _, _ -> ToolDecision.Allow },
                        idempotencyKey = { input, _ -> "pay:${input.item}" },
                        retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.seconds),
                    ) { _, _, _ -> attempts++; throw interruption() }
                }
            }
            val started = testScheduler.currentTime

            val call = agent.invoke("go").toolCalls.single()

            // Only the author's ToolException says that nothing was done; an interrupted request may have been sent.
            val expected = if (interruption() is ToolException) ToolCallOutcome.Failed else ToolCallOutcome.Unknown
            assertEquals(expected, call.outcome, interruption().toString())
            assertEquals(1, attempts, interruption().toString())
            assertEquals(0L, testScheduler.currentTime - started, interruption().toString())
        }
    }

    @Test
    fun `a tool attempt that failed on a provider failure, a model call timeout or an I O failure is still retried`() = runTest {
        val passing = listOf<() -> Throwable>(
            { ProviderException(503, "overloaded") },
            { RateLimitException() },
            { KaitTimeoutException(2.seconds, perModelCall = true) },
            { SocketTimeoutException("read timed out") },
            { IOException("connection reset") },
            { IllegalStateException("flaky") },
        )
        for (failure in passing) {
            val (attempts, _) = toolAttempts(failure)
            assertEquals(3, attempts, failure().toString())
        }
    }

    @Test
    fun `a JVM error in a tool attempt reaches the caller as it is after one attempt and no wait`() = runTest {
        val policy = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.seconds)
        for (error in listOf<Error>(OutOfMemoryError("test heap"), NoClassDefFoundError("dev/ryvn/Missing"))) for (tool in listOf("lookup", "pay")) {
            var attempts = 0
            val model = FakeModel.ofSteps(FakeStep.toolCall(tool, buildJsonObject { put("item", "a") }), FakeStep.reply("done"))
            val agent = createAgent {
                this.model = model
                maxRetries = 3
                tools {
                    readTool<VetoLookup>("lookup", "Lookup", retry = policy) { attempts++; throw error }
                    writeTool<VetoLookup>(
                        "pay", "Pay",
                        allow = { _, _ -> ToolDecision.Allow },
                        idempotencyKey = { input, _ -> "pay:${input.item}" },
                        retry = policy,
                    ) { _, _, _ -> attempts++; throw error }
                }
            }
            val started = testScheduler.currentTime

            val thrown = assertFailsWith<Error>("$tool, $error") { agent.invoke("go") }

            assertEquals(error::class, thrown::class, tool)
            assertTrue(generateSequence<Throwable>(thrown) { it.cause }.any { it === error }, "$tool: $thrown")
            assertEquals(1, attempts, "$tool, $error")
            assertEquals(0L, testScheduler.currentTime - started, "$tool, $error")
            assertEquals(1, model.requests.size, "$tool, $error")
        }
    }

    @Test
    fun `a vetoed write failure is not retried and keeps the outcome its exception means`() = runTest {
        var attempts = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("pay", buildJsonObject { put("item", "a") }), FakeStep.reply("done"))
            maxRetries = 0
            tools {
                writeTool<VetoLookup>(
                    "pay", "Pay",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "pay:${input.item}" },
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.milliseconds),
                ) { _, _, _ ->
                    attempts++
                    throw ToolException("pay", "the payment service refused the certificate", CertificateException("untrusted"))
                }
            }
        }
        val output = agent.invoke("go").messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals(1, attempts)
        assertTrue(output.isError)
        assertTrue("KAIT-E123" !in output.text, output.text)
    }
}
