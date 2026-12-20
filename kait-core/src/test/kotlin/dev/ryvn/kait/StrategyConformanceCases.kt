package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent

class AgentLoopConformanceTest : StrategyConformanceTest() {
    override val strategy = StrategyUnderTest { setup, task, caller ->
        val agent = createAgent<ConformanceCaller> {
            model = setup.model
            setup.tools(this)
            setup.settings(this)
        }
        val result = agent.invokeStructured<ConformanceAnswer>(task, context = caller)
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
    override val scopeEnds = 1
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
    override val scopeEnds = 1
}
