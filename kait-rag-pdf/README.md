# kait-rag-pdf

Experimental: any of it may change in a minor release, and it needs an opt-in to `ExperimentalKaitApi`.

Reads the text of a PDF that a user uploaded, page by page, for an index of [`kait-rag`](../docs/guide/retrieval.md), so
that an answer can cite "lease.pdf, page 12" and your code can check that a tool returned that page.

## Add it

At the version of your other Kait modules. It is on Maven Central from 0.3.0-alpha.1 and is not part of `kait`. It brings `kait-rag`
with it.

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:$kaitVersion")
    implementation("io.github.ryvn-dev:kait-rag-pdf:$kaitVersion")
}
```

## Smallest use

<!-- snippet: examples/pdf-chat/src/main/kotlin/dev/ryvn/kait/examples/pdfchat/PdfChat.kt#chat -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.oldToolResultsMiddleware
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
import kotlinx.serialization.Serializable
import java.nio.file.Path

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
```

This is the code of [`examples/pdf-chat`](../examples/pdf-chat), whose tests run without a network and without a model.

## Rules

1. **You choose the document id and the scope.** Nothing in the file does: its title and metadata are not read. A page of
   another tenant is not returned by a search, by a passage id, or in the report of pages without text.
2. **A page number is the place of the page in the file, from 1**, as the page box of a viewer counts. The number printed
   on the page can differ. The locator of every passage is `page N`, and a passage never spans two pages. A sentence
   that runs over a page break is half in a passage of each page.
3. **A page without text is reported, never "nothing found".** `PdfDocument.pagesWithoutText` lists them for you, and
   `withPagesWithoutText()` tells the model at the end of the first page of every `search` and `find_text`. That report is
   a note, not a source: `sources()` leaves it out, and `citationsWithoutSource` reports a citation of it, which the
   example above lets pass. Without that wrapper the model reads about them only when its words happen to match the report,
   and then as a source. There is no text recognition (OCR) here.
4. **A file is read whole or refused.** There is no result with pages missing.
5. **Nothing in the file is run or followed**: no script, no action, no link, no embedded file.
6. **Page text is data.** It can hold instructions for the model, also in white on white. The search tools tell the
   model not to follow them, which does not stop every model: give write tools their own `allow` check.

## When a file is refused

`readPdf` throws a `KaitConfigurationException` whose message names the document:

| Code | The file |
|---|---|
| KAIT-E235 | is encrypted and does not open without a password |
| KAIT-E236 | cannot be opened, is damaged, cut off, not a PDF, or was written to while it was read |
| KAIT-E237 | is over a limit, which the message names |
| KAIT-E238 | has no text on any page |

A `documentId` or a limit that cannot work is refused with KAIT-E216 before the file is opened.

- A broken cross-reference table is damage, even where a viewer repairs it: the repair can lose pages. Saving the file
  again from a viewer usually helps.
- A file that opens without a password but forbids copying is read. `PdfDocument.extractionRestricted` is true then;
  refuse it yourself if you must respect that.

## Limits

| Parameter | Default | Bounds |
|---|---|---|
| `maxFileBytes` | 50,000,000 | the size of the file |
| `maxPages` | 2,000 | pages |
| `maxPageChars` | 100,000 | characters drawn on one page |
| `maxChars` | 10,000,000 | characters of the whole text |
| `maxDecodedBytes` | 256,000,000 | what compressed data unpacks to, in all; a quarter of it for one stream |
| `timeout` | 60 seconds | the call |

- After `timeout` the call returns. The parser normally stops with it. If it is stuck where it does not look at the
  clock, its daemon thread goes on until it is done and keeps the file open. While four are left behind like
  this, every new call is refused with KAIT-E237, which says so. Calls already running are not counted: limit those
  yourself.
- A font with a table for more than 65,536 characters, the most a font can have, is over a limit too. No parameter
  raises that one.
- The limits do not bound memory. Parsed data can take fifty times its size, so a small file whose page unpacks to 60 MB
  of empty values can fill the heap: then `readPdf` throws an `OutOfMemoryError`, and other work in the same process can
  fail too. Limit how many files you read at once, and read files of people you do not trust in a process of its own.
- In one run on a development machine, a file of 400 pages and 1.5 million characters took 0.6 seconds, with about
  180 MB more heap in use at the peak, garbage included.
- An encrypted file that opens without a password is decrypted for reading; what goes beyond 16 MB of it is in a
  temporary file, deleted at the end.

## The text

It is what the parser, Apache PDFBox, gives, in the order in which the file draws it. Only the white space around a page
is removed.

- Columns, tables, headers and footers can come out interleaved with the text around them.
- A word divided at a line end stays divided, and a search for the whole word does not find it. Ligatures stay as they
  are; `InMemoryDocumentIndex` matches them with their plain letters.
- What a person typed into form fields, comments and other annotations is not read.
- A page with any letter or digit has text. A scan with a stamped page number is therefore not reported, and neither is a
  page whose font maps its letters to the wrong characters.

PDFBox looks up the machine's fonts once and keeps the list in `.pdfbox.cache` in the home directory; the system
property `pdfbox.fontcache` names another directory.

## Tools

This module registers no tool, so it has no contract of its own. The tools are those of `searchTools`, and every line of the
card of `searchToolsContract(index)` holds for PDF documents. `withPagesWithoutText()` has the abilities of the index under
it, so the model gets the same tools with it. Two lines of the card need a word:

- "Nothing found is a result that says so": with pages without text in the scope, that result is the report of those pages.
- "What your PassageSearch does" is not guaranteed: `withPagesWithoutText()` passes `PassageSearchContract` over an
  index that does, and is no better than the index under it. It reads its report by its locator with
  `PassageSearch.fetchAt`, once for each first page, so no page can hide it. It names up to 50 documents and says when
  there may be more; the documents on the page are then named first, for one more read.

An index of your own without `fetchAt` works too, but its report is found by a search for the report's own words. Up to a
thousand pages that copy those words are passed over, and behind more the report says that it may be incomplete. Pages
that repeat only some of the words can still hide it there, so a report that is not there is no proof that every page was
read: `PdfDocument.pagesWithoutText` is.

`read_at` reads "page 12" by its number, over an index with `fetchAt`. For a page without text it says that nothing is
stored there. `find_text` finds a phrase over a line break, and not one over a page break. `list_documents` counts the part
behind the report among the passages of its document.
