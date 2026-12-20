@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.ToolException
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KtorErrorTableTest {
    private fun errorTable(): List<List<String>> {
        val candidates = listOf(
            File("docs/ktor-errors.md"),
            File("../docs/ktor-errors.md"),
            File("../../docs/ktor-errors.md"),
        )
        val doc = candidates.firstOrNull { it.isFile }
            ?: error("docs/ktor-errors.md not found from ${File(".").absolutePath}")
        return doc.readLines()
            .filter { it.startsWith("| KAIT-E") }
            .map { line -> line.trim().trim('|').split('|').map { it.trim() } }
    }

    @Test
    fun `documented error table matches the route mapping`() {
        val rows = errorTable()
        assertTrue(rows.size >= 16, "expected the full explicit mapping table, got ${rows.size} rows")
        for ((code, http, type, retryable) in rows) {
            val (status, body) = kaitHttpError(KaitConfigurationException(code, "probe"))
            assertEquals(http.toInt(), status.value, "$code HTTP status")
            assertEquals(type, body.error.type, "$code error type")
            assertEquals(code, body.error.code, "$code body code")
            if (retryable != "depends") {
                assertEquals(retryable.toBoolean(), body.error.retryable, "$code retryable")
            }
        }
    }

    @Test
    fun `after a write ran no documented code is retryable and the rest of each row holds`() {
        for ((code, http, type) in errorTable()) {
            val (status, body) = kaitHttpError(KaitConfigurationException(code, "probe"), afterWrite = true)
            assertEquals(http.toInt(), status.value, "$code HTTP status")
            assertEquals(type, body.error.type, "$code error type")
            assertEquals(code, body.error.code, "$code body code")
            assertEquals(false, body.error.retryable, "$code retryable after a write")
        }
        assertEquals(false, kaitHttpError(ProviderException(500, "down"), afterWrite = true).second.error.retryable)
    }

    @Test
    fun `provider error retryable depends on provider status`() {
        assertEquals(true, kaitHttpError(ProviderException(500, "down")).second.error.retryable)
        assertEquals(true, kaitHttpError(ProviderException(null, "network")).second.error.retryable)
        assertEquals(false, kaitHttpError(ProviderException(400, "bad")).second.error.retryable)
    }

    @Test
    fun `a provider error with status 429, such as an exhausted quota, maps like any other permanent one`() {
        val (status, body) = kaitHttpError(ProviderException(429, "quota"))
        val (permanentStatus, permanentBody) = kaitHttpError(ProviderException(401, "key"))
        assertEquals(502, status.value)
        assertEquals(permanentStatus, status)
        assertEquals(permanentBody.error.type, body.error.type)
        assertEquals("KAIT-E301", body.error.code)
        assertEquals(false, body.error.retryable)
    }

    @Test
    fun `unlisted codes and unknown failures use the documented fallbacks`() {
        val (configStatus, configBody) = kaitHttpError(KaitConfigurationException("KAIT-E212", "probe"))
        assertEquals(500, configStatus.value)
        assertEquals("configuration_error", configBody.error.type)
        assertEquals(false, configBody.error.retryable)

        val (toolStatus, toolBody) = kaitHttpError(ToolException("lookup", "boom"))
        assertEquals(500, toolStatus.value)
        assertEquals("tool_error", toolBody.error.type)

        val (unknownStatus, unknownBody) = kaitHttpError(IllegalStateException("secret detail"))
        assertEquals(500, unknownStatus.value)
        assertEquals("internal_error", unknownBody.error.type)
        assertEquals(null, unknownBody.error.code)
        assertTrue(!unknownBody.error.message.contains("secret detail"))
    }
}
