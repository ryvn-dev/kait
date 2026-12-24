@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.retrieval

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.rag.Citation
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.InMemoryDocumentIndex
import dev.ryvn.kait.rag.PassageAbility
import dev.ryvn.kait.rag.PassageSearch
import dev.ryvn.kait.rag.SearchScope
import dev.ryvn.kait.rag.citationsWithoutSource
import dev.ryvn.kait.rag.searchTools
import dev.ryvn.kait.rag.searchToolsPrompt
import dev.ryvn.kait.rag.sources
import kotlinx.serialization.Serializable

// region agent
class User(val tenant: String)

@Serializable
class Answer(val text: String, val citations: List<Citation>)

fun indexPages(index: InMemoryDocumentIndex, tenant: String, contractId: String, pages: List<String>) {
    index.put(
        documentId = contractId,
        parts = pages.mapIndexed { i, text -> DocumentPart(text, locator = "page ${i + 1}") },
        scope = SearchScope("tenant" to tenant),
    )
}

fun contractAgent(model: ChatModel, index: PassageSearch, history: Checkpointer): Agent<User> = createAgent<User> {
    this.model = model
    checkpointer = history
    systemPrompt = "Answer from the contracts only and cite every passage you use. Say so when they do not hold the answer.\n" +
        searchToolsPrompt(index)
    tools {
        searchTools(index, about = "the user's contracts") { user -> SearchScope("tenant" to user.tenant) }
    }
}
// endregion

// region checked-answer
suspend fun ask(agent: Agent<User>, history: Checkpointer, question: String, user: User, chat: String): Answer {
    val answer = agent.invokeStructured<Answer>(question, user, conversationId = chat)
    val sources = history.load(chat).sources(answer.runId)
    val invented = citationsWithoutSource(answer.value.citations, sources)
    check(invented.isEmpty()) { "The answer cites passages that no tool returned: $invented" }
    return answer.value
}
// endregion

// region fewer-tools
fun exactLookupAgent(model: ChatModel, index: PassageSearch): Agent<User> = createAgent<User> {
    val offered = setOf(PassageAbility.FindText)
    this.model = model
    systemPrompt = "Answer from the contracts only.\n" + searchToolsPrompt(index, abilities = offered)
    tools {
        searchTools(index, about = "the user's contracts", abilities = offered) { user -> SearchScope("tenant" to user.tenant) }
    }
}
// endregion
