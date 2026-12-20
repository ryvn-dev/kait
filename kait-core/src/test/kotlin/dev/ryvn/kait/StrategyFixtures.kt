@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.Serializable

@Serializable
internal data class PlanExecuteStep(val action: String, val item: String)

@Serializable
internal data class PlanExecutePlan(val steps: List<PlanExecuteStep>)

@Serializable
internal data class ReflectionCritique(val approved: Boolean, val feedback: String)

internal suspend fun <C> planExecuteStrategy(
    planner: Agent<C>,
    executor: Agent<C>,
    goal: String,
    caller: C,
): Pair<String, Usage> = planner.runScope(caller) {
    val planned = planner.invokeStructured<PlanExecutePlan>("Plan: $goal", context = caller)
    val plan = planned.value
    var usage = planned.usage
    val outcomes = mutableListOf<String>()
    for (step in plan.steps) {
        val result = executor.invoke("Do ${step.action} for ${step.item}", context = caller)
        usage += result.usage
        outcomes += result.text
    }
    outcomes.joinToString("; ") to usage
}

internal suspend fun <C> reflectionStrategy(
    writer: Agent<C>,
    critic: Agent<C>,
    publisher: Agent<C>,
    topic: String,
    caller: C,
    maxRounds: Int = 3,
): Pair<String, Usage> = writer.runScope(caller) {
    var draft = writer.invoke("Draft: $topic", context = caller)
    var usage = draft.usage
    repeat(maxRounds) {
        val reviewed = critic.invokeStructured<ReflectionCritique>(
            "Critique: ${draft.text}", context = caller,
        )
        usage += reviewed.usage
        val critique = reviewed.value
        if (critique.approved) {
            val published = publisher.invoke("Publish: ${draft.text}", context = caller)
            return@runScope published.text to usage + published.usage
        }
        draft = writer.invoke("Revise: ${draft.text}. Feedback: ${critique.feedback}", context = caller)
        usage += draft.usage
    }
    draft.text to usage
}
