# kait-rag-langchain4j

Experimental: any of it may change in a minor release, and it needs an opt-in to `ExperimentalKaitApi`.

An index for [`kait-rag`](../docs/guide/retrieval.md) whose passages are in a LangChain4j `EmbeddingStore`, found by
meaning instead of by words. You bring the store and the embedding model.

## Add it

At the version of your other Kait modules. It is on Maven Central from 0.3.0-alpha.1 and is not part of `kait`. It
brings `kait-rag` with it, and no store or model provider. It also brings `langchain4j-core` 1.25.0, so take the
artifacts of your store and model from the 1.25 line of LangChain4j.

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:$kaitVersion")
    implementation("io.github.ryvn-dev:kait-rag-langchain4j:$kaitVersion")
}
```

## Smallest use

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/retrieval/VectorIndex.kt#vector-index -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.langchain4j.data.segment.TextSegment
import dev.langchain4j.model.embedding.EmbeddingModel
import dev.langchain4j.store.embedding.EmbeddingStore
import dev.ryvn.kait.ExperimentalKaitApi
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

Pass the index to `searchTools` as you would the in-memory one ([Chat with a PDF](../docs/guide/retrieval.md#chat-with-a-pdf)).
The model gets the ranked search, `read_passage` and `read_at`. The exact search `find_text` and `list_documents` are not
offered with this index: a LangChain4j store only ranks by a vector, and cannot look into the text, count or list.

## What it does with the scope

- `put` stores each pair of the scope as metadata of every passage. You never write the metadata keys yourself. A scope
  key has letters, digits and underscores only: other characters are refused, because not every store can filter by them.
- Every search, later page, `fetch` and `fetchAt` sends the pairs to the store as one filter, joined with AND. Each hit
  is tested against the same filter again.
- A store that refuses the filter, or returns a segment outside it, fails the call with
  [KAIT-E260](../docs/errors.md#kait-e260). Kait does not filter the hits itself and go on: the store has already cut
  the list, so passages of the caller would be missing without a word.
- A store that something else filled fails with [KAIT-E261](../docs/errors.md#kait-e261) instead of "nothing found".
- Both are a `KaitConfigurationException`, which ends the run: your code gets it, and the model reads no result.

## Settings

| Parameter | Default | What it does |
|---|---|---|
| `minScore` | `0.0` | Leaves matches below this score out of a search, 0 to 1. With 0, a search always finds something in a scope that holds anything. The right value depends on the model: measure it on your documents |
| `maxMatches` | `50` | How many matches all pages of one query have together. For a page after them the model reads an error that says more may match |
| `chunkChars`, `overlapChars` | `1000`, `150` | How `put` splits a document, as in `chunkPassages` |
| `searchesEveryPassage` | `false` | Your word that the store compares the query with every passage of the scope. Without it a search that finds nothing tells the model that a passage may have been missed, not that nothing matched |

## What your store has to do

- **Filter by metadata while it searches.** An approximate index that takes its nearest candidates first and filters them
  afterwards can miss passages of a small scope, and `fetch` can miss an id that exists. Kait cannot see that, so it
  marks every page as possibly incomplete (`PassagePage.mayBeIncomplete`). Use an exact search, or an index that filters
  first, and set `searchesEveryPassage = true` for the exact search only.
- **Remove by a metadata filter, and add under given ids.** `put` replaces a document that way. A store that cannot is
  refused with KAIT-E260 before anything changes.
- **Compare values whole and case-sensitively.** Another comparison shows as a hit outside the filter: KAIT-E260.

The tests run `PassageSearchContract` on LangChain4j's in-memory store. No other store is tested in the normal build.
Run the contract on yours, as in [Your own index](../docs/guide/retrieval.md#your-own-index).

### PostgreSQL with pgvector

`PgVectorEmbeddingStore` of `langchain4j-pgvector` 1.25.0-beta35 filters after the vector index has ranked. What the
contract showed on pgvector 1.0.0 and PostgreSQL 17, with a small scope beside a much larger one:

- **A table without a vector index holds the contract**, in each of the store's metadata forms (`COMBINED_JSON`,
  `COMBINED_JSONB`, `COLUMN_PER_KEY`). The search is exact. Keep `useIndex(false)`, the store's default, create no
  vector index yourself, and set `searchesEveryPassage = true`.
- **With an HNSW index that PostgreSQL uses**, `fetch` returned null for some passages that exist. With
  `hnsw.iterative_scan = off`, or with a tenant larger than `hnsw.max_scan_tuples`, a scope with few passages gets an
  empty page from a search, null from `fetch` and nothing from `fetchAt`, so `read_at` says that the place is empty.
- **With an IVFFlat index** (`useIndex(true)`), the same happens whenever PostgreSQL uses the index, and a table that
  something else filled can read as empty instead of failing with KAIT-E261. The store makes that index when it makes
  the table, before any row is in it. Only `ivfflat.probes` equal to the number of lists, or
  `ivfflat.iterative_scan = relaxed_order`, passed every test.
- None of this raises an error. Kait sees an empty answer, not a broken filter, so KAIT-E260 does not catch it. Leave
  `searchesEveryPassage` at `false` with either index. A search that finds nothing then says that a passage may have been
  missed. `read_passage` and `read_at` have no such mark: they still say that the id or the place holds nothing.
- PostgreSQL decides for each query whether it uses the index. A table that passes today can fail when it grows.
- In `COLUMN_PER_KEY`, declare `kait_format`, `kait_id`, `kait_document`, `kait_locator`, `kait_scope` and one
  `kait_scope_<key>` column for each scope key. The store drops a key without a column when it writes.

To repeat the run, set `KAIT_TEST_PGVECTOR_URL` to the JDBC URL of a database that has the `vector` extension, and run
the tests of this module. `KAIT_TEST_PGVECTOR_INDEX` is `none`, `hnsw` or `ivfflat`, `KAIT_TEST_PGVECTOR_SETTINGS` is a
list of PostgreSQL settings such as `enable_seqscan=off,hnsw.iterative_scan=off`, and `KAIT_TEST_PGVECTOR_BULK` is the
size of the large tenant. Without the URL these tests are skipped.

## Limits

- `put` is not one step. The old passages stay until the new ones are embedded, then they are removed and the new ones
  added. A search in between can miss the document. When the store fails there, call `put` again. Do not put one document
  from two places at once.
- A store that shows writes with a delay shows `put` and `remove` with that delay.
- Passages of one embedding model cannot be searched with another. After a change of the model, put every document again,
  into a new collection or table.
- Queries are embedded with `embed(text)` and passages with `embedAll(segments)`, without an input type. For a model that
  needs a different one for each, set them in an `EmbeddingModel` of your own that calls it.
- The tokens of the embedding model are not in the run's usage and do not count toward `withBudget`.
- Cancelling a search interrupts the thread in the store or the model and waits for it. A client that ignores interrupts
  runs to its end first.
