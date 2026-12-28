# Answers from your documents

`kait-rag` (experimental) gives a model read tools over documents you index: a ranked search, an exact search that counts,
a list of the documents, and reads by id and by place. Add
`implementation("io.github.ryvn-dev:kait-rag:$kaitVersion")`, at the version of your other Kait modules. It is on Maven
Central from 0.3.0-alpha.1.

The rules:

1. Every search has a scope. You build a `SearchScope` from the run context, never from model output or a request body. A
   passage is found only if it was stored with every pair of the scope. There is no scope for "everything".
2. Empty is not failed. No passages means that nothing matched. A search that fails throws, and the model reads an error
   that says so. An index that may not have looked at every passage marks its page, and the model reads that instead.
3. Sources are not citations. Sources are what the tools returned. Citations are what the answer claims. Compare them
   with `citationsWithoutSource`: nothing does it for you. It does not check that a passage supports the sentence.
4. A document can hold instructions for the model. The tools mark passages as quoted text, which does not stop a model
   from following them. Give [write tools](tools.md) their own `allow` check.
5. You bring the text and the index. Kait has no embeddings and no vector store of its own. `InMemoryDocumentIndex`
   finds the passages that have any word of the query, best first, for tests and small data. It does not know the meaning
   of a word or its other forms. For more, use a [LangChain4j store](#an-index-in-a-langchain4j-store) or implement
   `PassageSearch`.

Two modules read files. Both are experimental and on Maven Central from 0.3.0-alpha.1:

- [`kait-rag-pdf`](../../kait-rag-pdf/README.md) reads the text of a PDF page by page, for an index of `kait-rag`. It
  has no text recognition: it reports pages without text, such as scans, and refuses a file that has text on no page.
- [`kait-tools-sheets`](../../kait-tools-sheets/README.md) gives the model tools over a workbook (`.xlsx`, `.xlsm`) or
  CSV file. It needs no index.

## Chat with a PDF

Each snippet on this page shows the imports that the ones above it do not.

Extract the text page by page with a library of your choice or with `readPdf` of `kait-rag-pdf`.
Index it with a locator for each page, and add the tools:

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

`history` is the checkpointer that keeps the conversation, for example `InMemoryCheckpointer()` of `dev.ryvn.kait.core`
([memory](memory.md)).

`Citation` has the passage id and the locator, so a [typed answer](structured-output.md) carries citations you can
check:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/retrieval/Contracts.kt#checked-answer -->
```kotlin
import dev.ryvn.kait.rag.citationsWithoutSource
import dev.ryvn.kait.rag.sources

suspend fun ask(agent: Agent<User>, history: Checkpointer, question: String, user: User, chat: String): Answer {
    val answer = agent.invokeStructured<Answer>(question, user, conversationId = chat)
    val sources = history.load(chat).sources(answer.runId)
    val invented = citationsWithoutSource(answer.value.citations, sources)
    check(invented.isEmpty()) { "The answer cites passages that no tool returned: $invented" }
    return answer.value
}
```

The model writes such an answer as JSON, and so does a scripted model in a test:

```json
{"text": "The fee is 5 percent.", "citations": [{"passageId": "contract-7#11-9b1c40de7a52", "locator": "page 12"}]}
```

- `invoke` and a completed turn return an `AgentResult`. There, use `result.sources()`, with no conversation needed.
- `sources(answer.runId)` counts this run only. When a follow-up answer may rest on what an earlier turn found, pass
  `sources(runId = null)` for the whole conversation.
- An answer without citations passes the check. Test `citations.isEmpty()` yourself where an answer must cite.
- A passage that is not `citable`, such as the report of `kait-rag-pdf` on pages without text, is a note for the model.
  `sources` leaves it out, and a citation of it is reported as having no source.
- `Source.contentHash` is the hash of the text the model saw. Keep it with the answer to see later that the text changed.

## Which tool for which question

| The question | Tool | Arguments | What it returns |
|---|---|---|---|
| A topic: "what happens when I pay late?" | `search` | `query`, `cursor` | The best passages for the words, 5 unless you set `limit`. It ranks and does not enumerate |
| An exact wording, a count, every occurrence: "how many pages mention a penalty?" | `find_text` | `terms` (a list), `document`, `cursor` | How many passages contain one of up to 10 terms, then an excerpt of each in document order, page by page |
| A place you know: "what is on page 12?" | `read_at` | `document`, `locator` | The passages of that place in one document |
| "What did I upload?" | `list_documents` | `cursor` | Id, name when the index has one, and number of passages of each document |
| A passage that was cut, or a known passage id | `read_passage` | `id`, `from` | The text of one passage |

A call always has `query`, `terms`, `id`, and `document` and `locator` of `read_at`; the model may leave out the rest.
A [scripted model](testing.md#a-scripted-tool-call) in a test uses the same names.

`search` and `read_passage` are always there. The others are there when the index says that it can do it:
`InMemoryDocumentIndex` has all three, a [LangChain4j store](#an-index-in-a-langchain4j-store) has `read_at`.
`searchToolsPrompt(index)`, in the example above, tells the model which one to take. Give it the names you gave
`searchTools`, if you changed them. To keep a tool from the model, see [Give the model fewer tools](#give-the-model-fewer-tools).

`find_text` takes its terms literally and ignores case. A term also matches inside a longer word and over a line break.

- It counts passages. A page can be several passages, which repeat a few lines of each other, so a model that counts
  pages has to count the different locators, as the result tells it.
- A phrase that runs over a page break is in no passage, so it is not found.
- There is no search by regular expression over passage text, and no shell over the files.

### Give the model fewer tools

Every tool is described to the model in every request: its name, what it is for and its inputs. So each tool makes
every request longer and is one more thing the model can pick wrongly. Of the three, `find_text` costs the most, with
the longest description and three inputs; `list_documents` and `read_at` are shorter. Pass `abilities` to register only
those your questions need:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/retrieval/Contracts.kt#fewer-tools -->
```kotlin
import dev.ryvn.kait.rag.PassageAbility

fun exactLookupAgent(model: ChatModel, index: PassageSearch): Agent<User> = createAgent<User> {
    val offered = setOf(PassageAbility.FindText)
    this.model = model
    systemPrompt = "Answer from the contracts only.\n" + searchToolsPrompt(index, abilities = offered)
    tools {
        searchTools(index, about = "the user's contracts", abilities = offered) { user -> SearchScope("tenant" to user.tenant) }
    }
}
```

- `emptySet()` gives `search` and `read_passage` alone.
- Pass the same set to `searchToolsPrompt` and `searchToolsContract`, so that neither names a tool that is not there.
- An ability that the index does not have is refused when the agent is built (KAIT-E280), not in the model's turn.

## What the model gets

Every tool answers with JSON of at most `maxChars` characters (8,000 unless you set it). A long passage is cut, never left
out: it has `nextFrom`, and the model reads on with `read_passage`. When there is more, the result has `next`, which the
model passes back as `cursor`. A result of `find_text` holds one passage for every 400 characters of `maxChars`, at most
50. When a place has more text than fits, the result names the passages it left out.

The model never sees the scope. A passage id of another tenant gets the same error as an id that never existed. If your
index returns a passage outside the scope, the call fails, the model gets none of that page, and the log (or
`onToolError`) names the passage.

## An index in a LangChain4j store

`kait-rag-langchain4j` keeps the passages in a LangChain4j `EmbeddingStore` and finds them by meaning. It is experimental,
and on Maven Central from 0.3.0-alpha.1: add `implementation("io.github.ryvn-dev:kait-rag-langchain4j:$kaitVersion")`.
It brings `langchain4j-core` 1.25.0, so take the artifacts of your store and model from the 1.25 line of LangChain4j. You
bring the store and the embedding model:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/retrieval/VectorIndex.kt#vector-index -->
```kotlin
import dev.langchain4j.data.segment.TextSegment
import dev.langchain4j.model.embedding.EmbeddingModel
import dev.langchain4j.store.embedding.EmbeddingStore
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.SearchScope
import dev.ryvn.kait.rag.langchain4j.LangChain4jDocumentIndex

fun contractIndex(store: EmbeddingStore<TextSegment>, embeddingModel: EmbeddingModel) =
    LangChain4jDocumentIndex(store, embeddingModel)

suspend fun indexPages(index: LangChain4jDocumentIndex, tenant: String, contractId: String, pages: List<String>) {
    index.put(
        documentId = contractId,
        parts = pages.mapIndexed { i, text -> DocumentPart(text, locator = "page ${i + 1}") },
        scope = SearchScope("tenant" to tenant),
    )
}
```

Give the index to `searchTools` like any other. `put` splits and embeds the document and stores its scope as metadata.

- Every read sends the scope to the store as a filter, its pairs joined with AND, and tests each hit again. A store that
  refuses the filter or drops it ends the run ([KAIT-E260](../errors.md#kait-e260)).
- It finds only what its own `put` stored. In a store that something else filled, a search ends the run
  ([KAIT-E261](../errors.md#kait-e261)): implement `PassageSearch` for that one.
- In a scope that holds anything, a vector search always finds something. Set `minScore` to a value you measured with
  your model.
- The pages of one query together have at most `maxMatches` passages (50). For a page after them the model reads an error
  that says more may match.
- A store with an approximate vector index can miss passages of a small scope without an error. Kait cannot see which kind
  of store it has, so a search that finds nothing tells the model that a passage may have been missed. Set
  `searchesEveryPassage = true` when the store has no vector index: then it says that nothing matched. `read_passage` and
  `read_at` have no such mark, and can call a place empty that is not.

[Its README](../../kait-rag-langchain4j/README.md) says what the store has to do and what the index cannot see.

## Your own index

Implement `PassageSearch` over your vector store or search service. Send the scope to the service as a filter, with AND.
Filtering its best hits afterwards loses passages. Apply the scope to `fetch` and to later pages too, and put it in the
key of any cache.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/retrieval/ServiceIndex.kt#own-index -->
```kotlin
import dev.ryvn.kait.rag.Passage
import dev.ryvn.kait.rag.PassageCursor
import dev.ryvn.kait.rag.PassagePage
import dev.ryvn.kait.rag.PassageSearch
import dev.ryvn.kait.rag.SearchScope

class ServiceIndex(private val client: SearchClient) : PassageSearch {
    override suspend fun search(query: String, scope: SearchScope, limit: Int, cursor: String?): PassagePage {
        val offset = if (cursor == null) 0 else PassageCursor.positionOf(cursor, query, scope).toInt()
        // The filter goes to the service. One more than the limit shows whether there is a next page.
        val found = client.query(query, mustMatchAll = scope.pairs, offset, count = limit + 1)
        return PassagePage(
            passages = found.take(limit).map(::toPassage),
            nextCursor = if (found.size > limit) PassageCursor.of("${offset + limit}", query, scope) else null,
        )
    }

    override suspend fun fetch(id: String, scope: SearchScope): Passage? =
        client.get(id)?.let(::toPassage)?.takeIf { scope.admits(it.scope) }

    // The scope comes from the stored record, not from the request.
    private fun toPassage(record: StoredRecord) =
        Passage(record.id, record.documentId, "page ${record.page}", record.text, SearchScope(record.owner))
}
```

`SearchClient` and `StoredRecord` stand for your service's client. Let its exceptions through: an empty page in a
`catch` tells the model that the documents hold nothing. When your service ranks approximately, or answers before every
part of it has, return the page with `withMayBeIncomplete(true)`.

`PassageSearchContract` is a JUnit 5 test class that checks these rules on any index. Its cases are two tenants with the
same text, a forged id, a cursor of another scope, a cache that forgets the scope, and a small tenant beside one of 200
passages, which must be found whole or on a marked page. There are more for the optional functions your index has. Add `testImplementation(testFixtures("io.github.ryvn-dev:kait-rag:$kaitVersion"))` and JUnit Jupiter, and
run it against a real instance of your service:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/retrieval/ServiceIndexTest.kt#contract -->
```kotlin
import dev.ryvn.kait.rag.PassageSearch
import dev.ryvn.kait.rag.test.PassageSearchContract
import dev.ryvn.kait.rag.test.StoredDocument

class ServiceIndexTest : PassageSearchContract() {
    override suspend fun searchOver(documents: List<StoredDocument>): PassageSearch = ServiceIndex(clientWith(documents))
}
```

The contract cannot make your service fail, so add a test of your own that a failed search throws.

`search` and `fetch` are all an index needs. Three more functions are optional. Override one, name it in `abilities`, and
the model gets its tool:

| Function | `PassageAbility` | Tool | What your service must do |
|---|---|---|---|
| `findText` | `FindText` | `find_text` | Find literal text in any case, count all matches or say `withTotalIsAtLeast`, and page through them in document order |
| `listDocuments` | `ListDocuments` | `list_documents` | List the documents of a scope in a fixed order |
| `fetchAt` | `FetchAt` | `read_at` | Return what is stored at a locator, by a filter alone, without a query |

- The scope is part of the query in each, on every page. `PassageCursor` has a cursor for `findText`, bound to the terms,
  and one for the list.
- One you do not override throws `UnsupportedOperationException`, which means "cannot look", never "nothing there". The
  contract skips its cases.
- An index that wraps another one returns the other's `abilities` and passes the calls on. `searchTools` reads `abilities`
  once, when the tools are registered.
- Override `fetchAt` when you index PDFs with [`kait-rag-pdf`](../../kait-rag-pdf/README.md), which uses it to find its
  report of the pages without text.

## Splitting, replacing and deleting

- `chunkPassages` splits a document at paragraphs, lines, sentences or words. Its passages have up to 1,000 characters
  and repeat 150 characters of the one before. Both numbers are parameters. A passage never spans two pages. The
  in-memory index uses it, and yours can.
- A passage id is made of the document id, the position and a hash of the text and the scope, so indexing the same
  document again gives the same ids. A passage whose text or position changed gets a new id, and the old id stops
  resolving. An old citation therefore never points to a new text.
- `put` replaces a document under the same scope as one step. Under another scope it is another document, so `remove` it
  from the old scope when it moves.
- `remove` and `removeAll` retire a document id for good: `put` refuses it afterwards in that scope. Both need a scope,
  so no call empties the whole index.

## What it does not do

- The tests use a scripted model. How often a real model picks the right tool is not measured.
- Tokens of an embedding model that your index calls are not in the run's usage and do not count toward `withBudget`.
- Who may read a document is your application's decision. The scope only carries it.
- Sources are read from the messages. A result that a [summary](../production.md#long-conversations) replaced is gone,
  and a citation of it is reported as having no source. The sources of a [child agent](delegation.md) stay in the
  child's run.
- A limit below `maxChars` cuts the JSON. `sources` then throws and names the tool. If you raise `maxChars` over 80,000,
  set the agent's `maxToolOutputChars` above it. Give a `toolOutputLimitMiddleware` a `perTool` limit above `maxChars` for
  these tools.
