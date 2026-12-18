package dev.ryvn.kait.ktor

import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolDeniedException
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AlphaClosureKtorTest {
    @Test
    fun `tool denial maps by code to 403 with KAIT code`() {
        val (status, body) = ToolDeniedException("purchase.create", "no").toHttpError()
        assertEquals(HttpStatusCode.Forbidden, status)
        assertEquals("approval_denied", body.error.type)
        assertEquals("KAIT-E114", body.error.code)
    }

    @Test
    fun `configuration error maps by code band with KAIT code`() {
        val error = KaitConfigurationException("KAIT-E207", "bad root")
        val (status, body) = error.toHttpError()
        assertEquals(HttpStatusCode.InternalServerError, status)
        assertEquals("configuration_error", body.error.type)
        assertEquals("KAIT-E207", body.error.code)
        assertTrue(!body.error.message.contains("bad root"))
    }
}
