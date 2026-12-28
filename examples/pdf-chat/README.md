# PDF chat example

A user uploads a PDF and asks about it. The answer comes back with the file and the page of every passage it cites, and
an answer that cites a page no tool returned is refused by code. A scanned page is reported, and another tenant's
file is never found.

The tests build their PDFs themselves and use scripted models, so they need no network and no key. To ask a real model
about a file of yours, set `OPENAI_API_KEY`:

```bash
./gradlew :examples:pdf-chat:test
./gradlew :examples:pdf-chat:run --args="/path/to/lease.pdf 'What is the rent?'"
```

## Three kinds of question

The model gets five read tools and, from `searchToolsPrompt`, five lines on which one is for which question. A test asks
these three about a file of 400 pages, and each answer cites its pages:

| Question | How it is looked up |
|---|---|
| How many pages mention a penalty? | `search` shows its best five passages, which is no count. `find_text` gives every match, 20 on a page of results: the model reads them all and counts the pages |
| What is the exact wording of a clause? | `find_text` with a phrase, which the file may break over two lines |
| What is on page 321? | `list_documents` for the id of the file, then `read_at` |

## A long conversation

`LongPdfChatTest` builds a file of 400 pages, each with one fact of its own, and asks 30 questions in one conversation,
each about another page. Every answer names its page.

The conversation keeps each search result, and without a bound every later request would carry them all again. The
example puts its tools in `oldToolResultsMiddleware(keepExchanges = 6)`: a request carries the search results of the
current question and the five before it, each at most 8,000 characters, and one line in place of each older one. The
questions and answers stay, so from turn 7 on a request grows by a few hundred characters a turn.

> **Warning:** The model can still read an old answer, but not the page it came from. An answer that cites a page from an
> earlier question is refused, as any page is that no search of the current turn returned: the model has to search again.

The number of stored messages is bounded by the checkpointer, 100 in memory by default. What the middleware does and what
it costs: [Old tool results](../../docs/guide/old-tool-results.md).

The rules, the limits and what the text of a PDF can look like: [`kait-rag-pdf`](../../kait-rag-pdf/README.md). It and
`kait-rag` are experimental, and on Maven Central from 0.3.0-alpha.1.
