@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.recipes.documents

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.InMemoryDocumentIndex
import dev.ryvn.kait.rag.PassageSearch
import dev.ryvn.kait.rag.SearchScope
import dev.ryvn.kait.rag.searchTools
import dev.ryvn.kait.rag.sources

class User(val tenant: String)

fun leaseIndex() = InMemoryDocumentIndex().apply {
    put(
        documentId = "lease-7",
        parts = listOf(
            DocumentPart("The rent is due on the first of the month.", locator = "page 1"),
            DocumentPart("Ending the lease takes three months' notice.", locator = "page 2"),
        ),
        scope = SearchScope("tenant" to "acme"),
    )
}

fun documentAgent(model: ChatModel, index: PassageSearch) = createAgent<User>(model) {
    systemPrompt = "Answer from the documents only. Say so when they do not hold it."
    tools {
        searchTools(index, about = "the user's contracts") { user ->
            SearchScope("tenant" to user.tenant)
        }
    }
}

suspend fun main() {
    val model = openAi("gpt-6-luna", reasoningEffort = "none")
    val agent = documentAgent(model, leaseIndex())
    val result = agent.invoke("How much notice does the lease need?", User("acme"))
    println(result.text)
    result.sources().forEach { println("- ${it.documentId}, ${it.locator}") }
}
