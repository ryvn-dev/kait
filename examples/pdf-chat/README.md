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

The rules, the limits and what the text of a PDF can look like: [`kait-rag-pdf`](../../kait-rag-pdf/README.md). It and
`kait-rag` are experimental, and on Maven Central after 0.2.0-alpha.2.
