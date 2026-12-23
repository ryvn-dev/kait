package dev.ryvn.kait.examples.structured

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StructuredOutputException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.test.FakeModel
import kotlinx.serialization.Serializable

@Serializable
enum class Category { BILLING, BUG, ACCOUNT, OTHER }

@Serializable
data class Ticket(val category: Category, val priority: Int, val summary: String)

sealed interface Triage {
    data class Classified(val ticket: Ticket) : Triage
    data class NeedsHuman(val reason: String) : Triage
}

fun triageAgent(chatModel: ChatModel): SimpleAgent = createAgent {
    model = chatModel
    systemPrompt = "Classify customer support emails. Priority 1 is urgent, 3 is low."
}

suspend fun triage(agent: SimpleAgent, email: String): Triage = try {
    val ticket = agent.invoke<Ticket>(email) { ticket ->
        if (ticket.priority in 1..3) null else "priority must be 1, 2 or 3"
    }
    Triage.Classified(ticket)
} catch (e: StructuredOutputException) {
    Triage.NeedsHuman(e.message.orEmpty())
}

fun modelFromEnvironment(): ChatModel {
    val apiKey = ApiKey.fromEnv()
    if (apiKey != null) {
        return openAi(
            model = System.getenv("OPENAI_MODEL")?.takeIf { it.isNotBlank() } ?: "gpt-6-luna",
            apiKey = apiKey,
            reasoningEffort = "none",
        )
    }
    println("OPENAI_API_KEY is not set: using a scripted FakeModel whose second answer is not JSON.")
    return FakeModel.scripted(
        """{"category":"BILLING","priority":1,"summary":"Charged twice this month"}""",
        "Sounds like a bug to me!",
        "Definitely a bug.",
    )
}

suspend fun main() {
    val agent = triageAgent(modelFromEnvironment())
    val emails = listOf(
        "I was charged twice for my subscription this month.",
        "The export button crashes the app every time I click it.",
    )
    for (email in emails) {
        when (val result = triage(agent, email)) {
            is Triage.Classified -> println("Ticket: ${result.ticket}")
            is Triage.NeedsHuman -> println("Needs a human: ${result.reason}")
        }
    }
}
