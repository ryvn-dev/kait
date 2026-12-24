# kait-rag

Experimental: any of it may change in a minor release, and it needs an opt-in to `ExperimentalKaitApi`.

Read tools over documents you index: `search` ranks, `read_passage` reads a passage by its id, `find_text` finds and counts
every passage with a word or phrase, `list_documents` shows what there is, and `read_at` reads a place such as page 12. The
last three are there when the index can do it. Every call has a scope your code builds from the run context, and you can
check a citation against what the tools returned. There are no embeddings, no vector store and no
file reader: use the small keyword index in memory, an index in a LangChain4j store with
[`kait-rag-langchain4j`](../kait-rag-langchain4j/README.md), or implement `PassageSearch` over an index of your own.

## Add it

At the version of your other Kait modules. It is on Maven Central after 0.2.0-alpha.2 and is not part of `kait`.

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:$kaitVersion")
    implementation("io.github.ryvn-dev:kait-rag:$kaitVersion")
    // For an index of your own: PassageSearchContract, a JUnit 5 test class.
    testImplementation(testFixtures("io.github.ryvn-dev:kait-rag:$kaitVersion"))
}
```

In Maven the contract is the `kait-rag` artifact with classifier `test-fixtures`.

## Smallest use

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/retrieval/Contracts.kt#agent -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.rag.Citation
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.InMemoryDocumentIndex
import dev.ryvn.kait.rag.PassageSearch
import dev.ryvn.kait.rag.SearchScope
import dev.ryvn.kait.rag.searchTools
import dev.ryvn.kait.rag.searchToolsPrompt
import kotlinx.serialization.Serializable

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
```

Which tool is for which question, checking the citations, an index of your own, and deleting documents:
[Answers from your documents](../docs/guide/retrieval.md).
