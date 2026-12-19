@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BlankConversationIdStatelessTest {
    @Ignore(
        "Row 87: conversationIdFor still maps null/blank to the shared \"default\" history; " +
            "blank is decided stateless, so the helper must refuse it instead. " +
            "Un-ignore with the fix and flip the default assertion in KaitKtorTest.",
    )
    @Test
    fun `blank or null conversation id is refused instead of joining the default history`() {
        for (conversationId in listOf<String?>(null, "", " ", "\t")) {
            val error = assertFailsWith<IllegalArgumentException>(
                "conversationId=$conversationId must not join a shared default history",
            ) {
                conversationIdFor("alice", conversationId)
            }
            assertTrue("stateless" in error.message!!, error.message)
        }
        assertTrue(conversationIdFor("alice", "support-1").endsWith(":support-1"))
    }
}
