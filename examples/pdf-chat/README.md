# PDF chat example

A user uploads a PDF and asks about it. The answer comes back with the file and the page of every passage it cites, and
an answer that cites a page no search returned is refused by code. A scanned page is reported, and another tenant's
file is never found.

The tests build their PDFs themselves and use scripted models, so they need no network and no key. To ask a real model
about a file of yours, set `OPENAI_API_KEY`:

```bash
./gradlew :examples:pdf-chat:test
./gradlew :examples:pdf-chat:run --args="/path/to/lease.pdf 'What is the rent?'"
```

## A long conversation

`LongPdfChatTest` builds a file of 400 pages, each with one fact of its own, and asks 30 questions in one conversation,
each about another page. Every answer names its page, and a page that an earlier turn's search returned is still caught
when no search of the current turn returned it.

| Turn | Characters in the model request |
|---|---|
| 1 | 8,121 |
| 10 | 59,207 |
| 20 | 115,965 |
| 26 to 30 | 150,016 to 150,020 |

> **Warning:** Each turn's search result stays in the conversation, so every later request carries it again. The request
> stops growing at turn 26 only because `InMemoryCheckpointer` keeps the last 100 messages. A store that keeps every
> message, as `JdbcConversationStore` does by default, sets no such end.

For a long chat, set the store's `maxMessages`, or add `summarizationMiddleware`
([Long conversations](../../docs/production.md#long-conversations)).

The rules, the limits and what the text of a PDF can look like: [`kait-rag-pdf`](../../kait-rag-pdf/README.md). It and
`kait-rag` are experimental, and on Maven Central after 0.2.0-alpha.2.
