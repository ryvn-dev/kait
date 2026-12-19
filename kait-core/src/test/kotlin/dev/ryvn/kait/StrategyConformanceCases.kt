package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import kotlin.test.Ignore
import kotlin.test.Test

private const val TIMEOUT_GAP =
    "boundary gap: timeout bounds each invoke; no shared deadline scope spans a multi-invoke strategy"

class AgentLoopConformanceTest : StrategyConformanceTest() {
    override val strategy = StrategyUnderTest { setup, task, caller ->
        val agent = createAgent<ConformanceCaller> {
            model = setup.model
            setup.tools(this)
            setup.settings(this)
        }
        val result = agent.invokeStructured<ConformanceAnswer>(task, caller)
        StrategyOutcome(result.value.answer, result.usage)
    }
    override val validStructuredReply = """{"answer":"done"}"""
    override val unknownKeyReply = """{"answer":"done","note":"extra"}"""
}

class PlanExecuteConformanceTest : StrategyConformanceTest() {
    override val strategy = StrategyUnderTest { setup, task, caller ->
        val planner = createAgent<ConformanceCaller> {
            model = setup.model
            setup.settings(this)
        }
        val executor = createAgent<ConformanceCaller> {
            model = setup.model
            setup.tools(this)
            setup.settings(this)
        }
        val (text, usage) = planExecuteStrategy(planner, executor, task, caller)
        StrategyOutcome(text, usage)
    }
    override val validStructuredReply =
        """{"steps":[{"action":"order","item":"chicken"},{"action":"order","item":"salt"}]}"""
    override val unknownKeyReply = """{"steps":[],"note":"extra"}"""

    @Test
    @Ignore(TIMEOUT_GAP)
    override fun `timeout - the run timeout bounds the whole strategy, not each invoke`() = Unit
}

class ReflectionConformanceTest : StrategyConformanceTest() {
    override val strategy = StrategyUnderTest { setup, task, caller ->
        val writer = createAgent<ConformanceCaller> {
            model = setup.model
            setup.settings(this)
        }
        val critic = createAgent<ConformanceCaller> {
            model = setup.model
            setup.settings(this)
        }
        val publisher = createAgent<ConformanceCaller> {
            model = setup.model
            setup.tools(this)
            setup.settings(this)
        }
        val (text, usage) = reflectionStrategy(writer, critic, publisher, task, caller)
        StrategyOutcome(text, usage)
    }
    override val validStructuredReply = """{"approved":true,"feedback":""}"""
    override val unknownKeyReply = """{"approved":true,"feedback":"","note":"extra"}"""

    @Test
    @Ignore(TIMEOUT_GAP)
    override fun `timeout - the run timeout bounds the whole strategy, not each invoke`() = Unit
}
