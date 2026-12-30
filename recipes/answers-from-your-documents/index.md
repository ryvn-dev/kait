# Answer from your own documents, with sources

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

`searchTools` gives the model a search over documents you index, and `sources()` tells you which passages it was given.
`kait-rag` is experimental. Add `implementation("io.github.ryvn-dev:kait-rag:$kaitVersion")`, at the version of your
other Kait modules (on Maven Central from 0.3.0-alpha.1).

```kotlin
@file:OptIn(ExperimentalKaitApi::class)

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
```

- The scope decides what a caller can find. Build it from the signed-in user, never from what the model or the request
  says.
- `sources()` lists what the search returned, not what the answer rests on. To have the model name the passages it used,
  and to check them, see [Chat with a PDF](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#chat-with-a-pdf).
- `InMemoryDocumentIndex` finds the passages that have any word of the query, for tests and small data. For more, use a
  [LangChain4j store](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#an-index-in-a-langchain4j-store), or implement
  [`PassageSearch`](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#your-own-index) over your own search service.
- You extract the text of your files yourself, page by page. [`kait-rag-pdf`](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-rag-pdf/README.md) does it for
  a PDF that holds text, not for a scan. It is experimental, and on Maven Central from 0.3.0-alpha.1.

The full page is [Answers from your documents](https://ryvn-dev.github.io/kait/guide/retrieval/index.md).
