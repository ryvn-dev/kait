package dev.ryvn.kait

import kotlin.test.Test

class PublicValueTypesTest {
    private val messages = listOf<Message>(Message.User("hi"))

    @Test
    fun `AgentState keeps value semantics and each with function changes one field`() {
        val base = AgentState(messages, step = 1, usage = Usage(1, 2))
        assertValueContract(
            base,
            same = AgentState(listOf(Message.User("hi")), 1, Usage(1, 2)),
            variants = mapOf(
                "messages" to base.withMessages(emptyList()),
                "step" to base.withStep(2),
                "usage" to base.withUsage(Usage(3, 4)),
            ),
        )
    }

    @Test
    fun `AgentResult keeps value semantics and each with function changes one field`() {
        val base = AgentResult("done", messages, Usage(1, 2), FinishReason.Stop).withRunId("run-1").withProviderAttempts(1)
        assertValueContract(
            base,
            same = AgentResult("done", listOf(Message.User("hi")), Usage(1, 2), FinishReason.Stop)
                .withRunId("run-1")
                .withProviderAttempts(1),
            variants = mapOf(
                "text" to base.withText("other"),
                "messages" to base.withMessages(emptyList()),
                "usage" to base.withUsage(Usage(3, 4)),
                "finishReason" to base.withFinishReason(FinishReason.Length),
                "runId" to base.withRunId("run-2"),
                "providerAttempts" to base.withProviderAttempts(2),
            ),
        )
    }

    @Test
    fun `StructuredResult keeps value semantics and each with function changes one field`() {
        val base = StructuredResult("value", Usage(1, 2)).withRunId("run-1")
        assertValueContract(
            base,
            same = StructuredResult("value", Usage(1, 2)).withRunId("run-1"),
            variants = mapOf(
                "value" to base.withValue("other"),
                "usage" to base.withUsage(Usage(3, 4)),
                "runId" to base.withRunId("run-2"),
            ),
        )
    }
}
