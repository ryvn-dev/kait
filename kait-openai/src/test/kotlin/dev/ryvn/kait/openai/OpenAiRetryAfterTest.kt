package dev.ryvn.kait.openai

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.core.createAgent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.security.cert.CertificateException
import java.time.Instant
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Retry-After is read strictly, in its seconds form and its three date forms, and kept only on a retried status. */
@OptIn(ExperimentalKaitApi::class)
class OpenAiRetryAfterTest {
    private val rfcExample = Instant.parse("1994-11-06T08:49:00Z")

    @Test
    fun `seconds - whole ASCII digits, optional surrounding spaces, zero kept, huge values saturate`() {
        assertEquals(Duration.ZERO, parseRetryAfter("0"))
        assertEquals(120.seconds, parseRetryAfter("120"))
        assertEquals(7.seconds, parseRetryAfter("007"))
        assertEquals(5.seconds, parseRetryAfter(" 5\t"))
        assertEquals(Duration.INFINITE, parseRetryAfter("99999999999999999999999"))
    }

    @Test
    fun `seconds - signs, bare points, units, exponents and non-ASCII digits are not a wait`() {
        for (value in listOf("-5", "+5", "1.", ".5", "5s", "1e3", "", " ", "soon", "\u0663", "5 5", "0x10")) {
            assertNull(parseRetryAfter(value), "'$value'")
        }
    }

    @Test
    fun `seconds - a decimal fraction is read, rounded up to the millisecond`() {
        assertEquals(1500.milliseconds, parseRetryAfter("1.5"))
        assertEquals(21.milliseconds, parseRetryAfter("0.0201"))
        assertEquals(Duration.ZERO, parseRetryAfter("0.0"))
    }

    @Test
    fun `milliseconds - retry-after-ms wins when it is readable, and Retry-After counts otherwise`() {
        assertEquals(250.milliseconds, requestedWait(listOf("250"), listOf("9")))
        assertEquals(251.milliseconds, requestedWait(listOf("250.5"), listOf("9")))
        assertEquals(9.seconds, requestedWait(listOf("soon"), listOf("9")))
        assertEquals(9.seconds, requestedWait(listOf("250", "250"), listOf("9")))
        assertEquals(9.seconds, requestedWait(null, listOf("9")))
        assertNull(requestedWait(null, null))
    }

    @Test
    fun `dates - the three HTTP date forms of the RFC example all name 37 seconds ahead`() {
        assertEquals(37.seconds, parseRetryAfter("Sun, 06 Nov 1994 08:49:37 GMT", rfcExample))
        assertEquals(37.seconds, parseRetryAfter("Sunday, 06-Nov-94 08:49:37 GMT", rfcExample))
        assertEquals(37.seconds, parseRetryAfter("Sun Nov  6 08:49:37 1994", rfcExample))
        assertEquals(37.seconds, parseRetryAfter("Sun Nov 06 08:49:37 1994", rfcExample))
    }

    @Test
    fun `dates - a date already past waits zero, and the wait keeps its milliseconds, rounded up`() {
        assertEquals(Duration.ZERO, parseRetryAfter("Sun, 06 Nov 1994 08:49:37 GMT", Instant.parse("1994-11-06T09:00:00Z")))
        assertEquals(Duration.ZERO, parseRetryAfter("Sun, 06 Nov 1994 08:49:37 GMT", Instant.parse("1994-11-06T08:49:37Z")))
        assertEquals(1501.milliseconds, parseRetryAfter("Sun, 06 Nov 1994 08:49:37 GMT", Instant.parse("1994-11-06T08:49:35.499Z")))
        assertEquals(1501.milliseconds, parseRetryAfter("Sun, 06 Nov 1994 08:49:37 GMT", Instant.parse("1994-11-06T08:49:35.4995Z")))
    }

    @Test
    fun `dates - a two-digit year more than 50 years ahead is read as the latest past year with those digits`() {
        val now = Instant.parse("2026-12-22T00:00:00Z")
        val ahead = parseRetryAfter("Tuesday, 01-Jan-75 00:00:00 GMT", now)!!
        assertTrue(ahead > (48 * 365).days, "2075 is ahead: $ahead")
        assertEquals(Duration.ZERO, parseRetryAfter("Saturday, 01-Jan-77 00:00:00 GMT", now))
    }

    @Test
    fun `dates - a wrong weekday, an impossible day, lowercase names, another zone or a short field is not a wait`() {
        val malformed = listOf(
            "Mon, 06 Nov 1994 08:49:37 GMT",
            "Sun, 31 Nov 1994 08:49:37 GMT",
            "Sun, 06 Nov 1994 24:00:00 GMT",
            "sun, 06 nov 1994 08:49:37 GMT",
            "Sun, 06 Nov 1994 08:49:37 UTC",
            "Sun, 06 Nov 1994 08:49:37 +0000",
            "Sun, 6 Nov 1994 08:49:37 GMT",
            "Sun, 06 Nov 94 08:49:37 GMT",
            "Sun 06 Nov 1994 08:49:37 GMT",
            "Sun, 06 November 1994 08:49:37 GMT",
            "Sun, 06-Nov-94 08:49:37 GMT",
            "Sunday, 06-Nov-1994 08:49:37 GMT",
            "Sun Nov 6 08:49:37 1994",
            "Sun Nov  6 08:49:37 1994 GMT",
            "1994-11-06T08:49:37Z",
        )
        for (value in malformed) assertNull(parseRetryAfter(value, rfcExample), value)
    }

    @Test
    fun `header - only a single value is read`() {
        assertNull(parseRetryAfterHeader(null))
        assertNull(parseRetryAfterHeader(emptyList()))
        assertNull(parseRetryAfterHeader(listOf("3", "3")))
        assertEquals(3.seconds, parseRetryAfterHeader(listOf("3")))
    }

    private fun model(status: HttpStatusCode, body: String, vararg retryAfter: String): OpenAiChatModel = OpenAiChatModel(
        apiKey = ApiKey("test-key"),
        model = "m",
        httpClient = HttpClient(
            MockEngine {
                val headers = buildList {
                    add(HttpHeaders.ContentType to listOf("application/json"))
                    if (retryAfter.isNotEmpty()) add(HttpHeaders.RetryAfter to retryAfter.toList())
                }
                respond(ByteReadChannel(body), status, headersOf(*headers.toTypedArray()))
            },
        ) { expectSuccess = false },
    )

    private fun request(model: OpenAiChatModel) = ModelRequest(model = model, messages = listOf(Message.User("hi")))

    @Test
    fun `adapter - a 5xx, 408 or 409 keeps its wait and a 429 rate limit keeps its own`() = runTest {
        val retried = listOf(
            HttpStatusCode.RequestTimeout, HttpStatusCode.Conflict,
            HttpStatusCode.InternalServerError, HttpStatusCode.BadGateway, HttpStatusCode.ServiceUnavailable,
        )
        for (status in retried) {
            val chat = model(status, """{"error":{"message":"busy"}}""", "2")
            val error = assertFailsWith<ProviderException> { chat.complete(request(chat)) }
            assertEquals(2.seconds, error.retryAfter, status.toString())
        }
        val limited = model(HttpStatusCode.TooManyRequests, """{"error":{"message":"slow down"}}""", "0")
        assertEquals(Duration.ZERO, assertFailsWith<RateLimitException> { limited.complete(request(limited)) }.retryAfter)
    }

    @Test
    fun `adapter - a client error or an exhausted quota drops the wait, and two values give none`() = runTest {
        val badRequest = model(HttpStatusCode.BadRequest, """{"error":{"message":"bad"}}""", "2")
        assertNull(assertFailsWith<ProviderException> { badRequest.complete(request(badRequest)) }.retryAfter)
        val quota = model(HttpStatusCode.TooManyRequests, """{"error":{"code":"insufficient_quota","message":"quota"}}""", "2")
        val quotaError = assertFailsWith<ProviderException> { quota.complete(request(quota)) }
        assertEquals(429, quotaError.statusCode)
        assertNull(quotaError.retryAfter)
        val twice = model(HttpStatusCode.TooManyRequests, """{"error":{"message":"slow down"}}""", "2", "4")
        assertNull(assertFailsWith<RateLimitException> { twice.complete(request(twice)) }.retryAfter)
    }

    private fun answering(status: HttpStatusCode, body: String, shouldRetry: String, calls: () -> Unit = {}): OpenAiChatModel = OpenAiChatModel(
        apiKey = ApiKey("test-key"),
        model = "m",
        httpClient = HttpClient(
            MockEngine {
                calls()
                respond(body, status, headersOf("x-should-retry" to listOf(shouldRetry), HttpHeaders.RetryAfter to listOf("0")))
            },
        ) { expectSuccess = false },
    )

    @Test
    fun `answer - x-should-retry is read as true or false on any refused status, and any other value is no answer`() = runTest {
        for ((value, expected) in listOf("true" to true, "false" to false, "True" to null, "1" to null, "" to null)) {
            for (status in listOf(HttpStatusCode.BadRequest, HttpStatusCode.ServiceUnavailable)) {
                val chat = answering(status, """{"error":{"message":"no"}}""", value)
                assertEquals(expected, assertFailsWith<ProviderException> { chat.complete(request(chat)) }.shouldRetry, "$status '$value'")
            }
        }
    }

    @Test
    fun `answer - a 429 the provider says not to retry is not a rate limit to wait out`() = runTest {
        val body = """{"error":{"message":"slow down"}}"""
        val vetoed = answering(HttpStatusCode.TooManyRequests, body, "false")
        val failure = assertFailsWith<ProviderException> { vetoed.complete(request(vetoed)) }
        assertEquals(429, failure.statusCode)
        assertEquals(Duration.ZERO, failure.retryAfter)
        assertTrue("said not to retry" in failure.message.orEmpty(), failure.message)
        val retried = answering(HttpStatusCode.TooManyRequests, body, "true")
        assertFailsWith<RateLimitException> { retried.complete(request(retried)) }
    }

    @Test
    fun `answer - the agent repeats a 400 the provider says to retry and sends a vetoed 503 or 429 once`() = runBlocking {
        val expected = listOf(
            Triple(HttpStatusCode.BadRequest, "true", 4), Triple(HttpStatusCode.BadRequest, "none", 1),
            Triple(HttpStatusCode.ServiceUnavailable, "false", 1), Triple(HttpStatusCode.TooManyRequests, "false", 1),
        )
        for ((status, answer, attempts) in expected) {
            var calls = 0
            val chat = answering(status, """{"error":{"message":"no"}}""", answer) { calls++ }
            assertFailsWith<ProviderException> { createAgent { model = chat }.invoke("hi") }
            assertEquals(attempts, calls, "$status $answer")
        }
    }

    @Test
    fun `veto - a certificate failure whose text names the key is redacted, keeps its type and stack and is not retried`() = runBlocking {
        var calls = 0
        val thrown = SSLHandshakeException("handshake failed for test-key").apply {
            initCause(CertificateException("certificate of test-key expired"))
        }
        val chat = OpenAiChatModel(
            apiKey = ApiKey("test-key"),
            model = "m",
            httpClient = HttpClient(
                MockEngine {
                    calls++
                    throw thrown
                },
            ) { expectSuccess = false },
        )
        val error = assertFailsWith<ProviderException> { createAgent { model = chat }.invoke("hi") }
        assertEquals(1, calls)
        val causes = generateSequence(error.cause) { it.cause }.toList()
        assertIs<SSLHandshakeException>(causes.first())
        assertEquals(thrown.stackTrace.first(), causes.first().stackTrace.first())
        assertTrue(causes.any { it is CertificateException }, causes.toString())
        assertFalse(causes.any { "test-key" in it.message.orEmpty() }, causes.toString())
    }
}
