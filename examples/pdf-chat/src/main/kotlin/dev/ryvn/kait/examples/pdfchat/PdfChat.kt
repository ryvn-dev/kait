@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.pdfchat

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.oldToolResultsMiddleware
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.rag.Citation
import dev.ryvn.kait.rag.InMemoryDocumentIndex
import dev.ryvn.kait.rag.SearchScope
import dev.ryvn.kait.rag.Source
import dev.ryvn.kait.rag.citationsWithoutSource
import dev.ryvn.kait.rag.pdf.PdfDocument
import dev.ryvn.kait.rag.pdf.readPdf
import dev.ryvn.kait.rag.pdf.withPagesWithoutText
import dev.ryvn.kait.rag.searchTools
import dev.ryvn.kait.rag.searchToolsPrompt
import dev.ryvn.kait.rag.sources
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import java.nio.file.Path

// region chat
class User(val tenant: String)

@Serializable
class Answer(val text: String, val citations: List<Citation>)

class CheckedAnswer(val text: String, val sources: List<Source>)

class PdfChat(model: ChatModel) {
    private val index = InMemoryDocumentIndex()
    private val search = index.withPagesWithoutText()
    private val history = InMemoryCheckpointer()
    private val agent = createAgent<User> {
        this.model = model
        checkpointer = history
        systemPrompt = "Answer from the user's files only and cite every passage you use. Say so when they do not hold " +
            "the answer, and when it may be on a page without text.\n" + searchToolsPrompt(search)
        // The history keeps every result; a request carries those of its last 6 questions, and one line for each older one.
        middleware {
            use(oldToolResultsMiddleware(keepExchanges = 6) {
                searchTools(search, about = "the user's PDF files") { user -> scopeOf(user) }
            })
        }
    }

    // The tenant comes from the signed-in user, never from the file or the model.
    private fun scopeOf(user: User) = SearchScope("tenant" to user.tenant)

    suspend fun upload(documentId: String, file: Path, user: User): PdfDocument {
        val pdf = readPdf(documentId, file)
        index.put(pdf.documentId, pdf.parts, scopeOf(user))
        return pdf
    }

    suspend fun ask(question: String, user: User, chat: String): CheckedAnswer {
        val conversation = "${user.tenant}/$chat"
        val answer = agent.invokeStructured<Answer>(question, user, conversation)
        val returned = history.load(conversation).sources(answer.runId)
        // The report of pages without text is a note, not a source: citing it is no reason to refuse the answer.
        val invented = citationsWithoutSource(answer.value.citations, returned)
            .filterNot { search.fetch(it.passageId.trim(), scopeOf(user))?.citable == false }
        check(invented.isEmpty()) { "The answer cites pages that no tool returned: $invented" }
        val cited = answer.value.citations.map { it.passageId.trim() }.toSet()
        return CheckedAnswer(answer.value.text, returned.filter { it.passageId in cited })
    }
}
// endregion

fun main(args: Array<String>): Unit = runBlocking {
    require(args.size == 2) { "Pass a PDF file and a question: --args=\"lease.pdf 'What is the rent?'\"" }
    val chat = PdfChat(openAi(System.getenv("OPENAI_MODEL") ?: "gpt-6-luna"))
    val user = User("demo")
    val file = Path.of(args[0])
    val pdf = chat.upload(file.fileName.toString(), file, user)
    println("${pdf.pageCount} pages; without text: ${pdf.pagesWithoutText}")
    val answer = chat.ask(args[1], user, "chat-1")
    println(answer.text)
    answer.sources.forEach { println("- ${it.documentId}, ${it.locator}") }
}
