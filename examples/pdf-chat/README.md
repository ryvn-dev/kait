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

Each turn's search result stays in the conversation, so every later request carries it again. The example bounds that
with `InMemoryCheckpointer(maxMessages = 20)`: a request carries the search results of the five turns before it, each at
most 8,000 characters, and stops growing at turn 6.

> **Warning:** The cost is that the model reads nothing of a turn older than those five, its question and its answer
> included, and the stored conversation no longer holds it. An answer that cites a page from a search result that has
> left the conversation is refused, as any page is that no search of the current turn returned.

A store that keeps every message, as `JdbcConversationStore` does by default, sets no such bound: pass its
`maxMessages`. To keep a summary of the older turns instead, at the price of a model call, add
`summarizationMiddleware` ([Long conversations](../../docs/production.md#long-conversations)).

The rules, the limits and what the text of a PDF can look like: [`kait-rag-pdf`](../../kait-rag-pdf/README.md). It and
`kait-rag` are experimental, and on Maven Central after 0.2.0-alpha.2.
