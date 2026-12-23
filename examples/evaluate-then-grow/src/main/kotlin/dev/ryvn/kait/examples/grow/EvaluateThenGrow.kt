package dev.ryvn.kait.examples.grow

import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.withBudget
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList

@Serializable
data class Expansion(val enough: Boolean, val tasks: List<String>)

@Serializable
data class Finding(val task: String, val evidence: String)

@Serializable
data class Lookup(val topic: String)

data class ResearchResult(
    val findings: List<Finding>,
    val rounds: Int,
    val toolCalls: Int,
    val usage: Usage,
)

class Sources(private val facts: Map<String, String>) {
    val lookups = CopyOnWriteArrayList<String>()

    fun lookup(topic: String): String {
        lookups += topic
        return facts[topic] ?: "no source for $topic"
    }
}

fun growPlanner(model: ChatModel): SimpleAgent = createAgent {
    this.model = model
    systemPrompt = "You grow a research plan from evidence. Given a question and the " +
        "evidence so far, reply enough = true with no tasks when the evidence answers " +
        "the question. Otherwise propose only the next few lookup tasks the evidence " +
        "shows are needed, never the whole plan up front."
}

fun researcher(model: ChatModel, sources: Sources): SimpleAgent = createAgent {
    this.model = model
    systemPrompt = "Look up exactly the given topic with the lookup tool, then report " +
        "the task and the evidence you found."
    tools {
        readTool<Lookup>("lookup", "Look up one topic in the sources") { sources.lookup(it.topic) }
    }
}

suspend fun evaluateThenGrow(
    planner: SimpleAgent,
    researcher: SimpleAgent,
    sources: Sources,
    question: String,
    maxRounds: Int = 4,
    maxTokens: Int = 50_000,
): ResearchResult = withBudget(maxTokens = maxTokens) {
    val findings = mutableListOf<Finding>()
    var usage = Usage()
    var rounds = 0
    while (rounds < maxRounds) {
        rounds++
        val evidence = findings.joinToString("\n") { "- ${it.task}: ${it.evidence}" }
            .ifBlank { "(none yet)" }
        val expansion = planner.invokeStructured<Expansion>(
            "Question: $question\nEvidence so far:\n$evidence",
        )
        usage += expansion.usage
        if (expansion.value.enough || expansion.value.tasks.isEmpty()) break
        val batch = coroutineScope {
            expansion.value.tasks.map { task ->
                async { researcher.invokeStructured<Finding>("Look up: $task") }
            }.awaitAll()
        }
        batch.forEach {
            findings += it.value
            usage += it.usage
        }
    }
    ResearchResult(findings, rounds, sources.lookups.size, usage)
}

suspend fun fixedPlan(
    researcher: SimpleAgent,
    sources: Sources,
    tasks: List<String>,
    maxTokens: Int = 50_000,
): ResearchResult = withBudget(maxTokens = maxTokens) {
    var usage = Usage()
    val findings = mutableListOf<Finding>()
    for (task in tasks) {
        val finding = researcher.invokeStructured<Finding>("Look up: $task")
        findings += finding.value
        usage += finding.usage
    }
    ResearchResult(findings, rounds = 1, toolCalls = sources.lookups.size, usage = usage)
}

fun scriptedModel(): ChatModel = FakeModel.ofSteps(
    FakeStep.reply("""{"enough":false,"tasks":["hotel prices"]}"""),
    FakeStep.toolCall("lookup", buildJsonObject { put("topic", "hotel prices") }),
    FakeStep.reply("""{"task":"hotel prices","evidence":"Hotel A costs 9000 for two nights."}"""),
    FakeStep.reply("""{"enough":true,"tasks":[]}"""),
)

suspend fun main() {
    val apiKey = ApiKey.fromEnv()
    val model: ChatModel = if (apiKey != null) {
        openAi(
            model = System.getenv("OPENAI_MODEL")?.takeIf { it.isNotBlank() } ?: "gpt-6-luna",
            apiKey = apiKey,
            reasoningEffort = "none",
        )
    } else {
        println("OPENAI_API_KEY is not set: using a scripted FakeModel.")
        scriptedModel()
    }
    val sources = Sources(mapOf("hotel prices" to "Hotel A costs 9000 for two nights."))
    val result = evaluateThenGrow(
        growPlanner(model),
        researcher(model, sources),
        sources,
        question = "Is there a hotel under 10000 for two nights?",
    )
    result.findings.forEach { println("${it.task}: ${it.evidence}") }
    println(
        "rounds: ${result.rounds}, tool calls: ${result.toolCalls}, " +
            "tokens: ${result.usage.totalTokens}",
    )
}
