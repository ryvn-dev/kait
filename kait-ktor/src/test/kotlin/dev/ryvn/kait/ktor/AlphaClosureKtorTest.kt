package dev.ryvn.kait.ktor

import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.NeedsHumanException
import dev.ryvn.kait.ToolApprovalDeniedException
import dev.ryvn.kait.ToolAuthorizationException
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AlphaClosureKtorTest {
    @Test
    fun `authorization denial maps by code to 403 with KAIT code`() {
        val (status, body) = ToolAuthorizationException("purchase.create").toHttpError()
        assertEquals(HttpStatusCode.Forbidden, status)
        assertEquals("authorization_denied", body.error.type)
        assertEquals("KAIT-E109", body.error.code)
    }

    @Test
    fun `approval denial maps by code to 403 with KAIT code`() {
        val (status, body) = ToolApprovalDeniedException("purchase.create").toHttpError()
        assertEquals(HttpStatusCode.Forbidden, status)
        assertEquals("approval_denied", body.error.type)
        assertEquals("KAIT-E110", body.error.code)
    }

    @Test
    fun `needs human maps by code with KAIT code`() {
        val (status, body) = NeedsHumanException("review").toHttpError()
        assertEquals(HttpStatusCode.UnprocessableEntity, status)
        assertEquals("needs_human", body.error.type)
        assertEquals("KAIT-E108", body.error.code)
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
