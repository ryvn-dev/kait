@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BlankConversationIdStatelessTest {
    @Test
    fun `blank or null conversation id is stateless and never joins a shared history`() {
        for (conversationId in listOf<String?>(null, "", " ", "\t")) {
            assertNull(conversationIdFor("alice", conversationId), "conversationId=$conversationId")
        }
        assertTrue(conversationIdFor("alice", "support-1")!!.endsWith(":support-1"))
    }
}
