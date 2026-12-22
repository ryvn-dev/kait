package dev.ryvn.kait.docs

import kotlin.test.Test
import kotlin.test.assertEquals

class DocumentedAgentsTest {
    @Test
    fun `every documented agent builds`() {
        val agents = listOf(
            dev.ryvn.kait.docs.readme.booking.bookingAgent,
            dev.ryvn.kait.docs.readme.quickstart.agent,
            dev.ryvn.kait.docs.readme.timelimits.agent,
            dev.ryvn.kait.docs.readme.tools.agent,
            dev.ryvn.kait.docs.readme.writetool.agent,
            dev.ryvn.kait.docs.readme.memory.agent,
            dev.ryvn.kait.docs.readme.context.agent,
            dev.ryvn.kait.docs.guide.tools.agent,
            dev.ryvn.kait.docs.guide.tools.watchedAgent,
            dev.ryvn.kait.docs.guide.models.localAgent,
            dev.ryvn.kait.docs.guide.models.responsesAgent,
            dev.ryvn.kait.docs.guide.models.typedEffortAgent,
            dev.ryvn.kait.docs.guide.production.agent,
            dev.ryvn.kait.docs.production.hooks.agent,
            dev.ryvn.kait.docs.production.guardrails.agent,
            dev.ryvn.kait.docs.production.tooling.agent,
            dev.ryvn.kait.docs.production.tooling.retryingAgent,
            dev.ryvn.kait.docs.production.observability.agent,
            dev.ryvn.kait.docs.production.summary.agent,
        )
        assertEquals(agents.size, agents.toSet().size)
    }
}
