# Docs server

A small read-only [MCP](https://modelcontextprotocol.io) server over the documentation site's own Markdown pages,
for coding agents. It has two tools:

| Tool | Takes | Returns |
|---|---|---|
| `search_kait_docs` | `query`, and `limit` (1 to 20, 5 when left out) | the best sections: page and section title, the address, a short summary |
| `read_kait_page` | `address` of a page of the site, with `#section` for one section | the Markdown of the page or section |

This is a prototype. Nothing builds or deploys it, it is not part of `preflight`, and it needs no account.

## What it is made of

- `@modelcontextprotocol/server` 2.6.0, the official TypeScript SDK, and its streamable HTTP handler
  `createMcpHandler`: a web-standard `fetch(Request)` that builds a new server object for each request and keeps
  nothing between requests. It answers a client of the 2026-07-28 revision in one JSON body, and an older client
  without a session, as one message of an event stream.
- `minisearch` 7.3.0 for the search, over sections cut at headings of level 1 to 3.
- Plain JavaScript modules for Node 22 or newer: no build step and no other dependency.

## The index is built when the site is deployed

A host that limits the CPU time of a request cannot index pages in a request. So there are three steps:

```bash
npm ci
node scripts/build-index.js <pages directory> <site address ending with /> dist/index.json   # at deploy time
node scripts/serve.js dist/index.json 8787                                                    # on this machine only
```

1. **Deploy time**: `scripts/build-index.js` reads every `<page>/index.md` under the directory, and `llms.txt`,
   and writes one JSON file: the pages, where their sections are, and the search index. The directory is the
   site as it was built: beside each `index.md` lies the built `index.html`, and the anchor of a section is the
   id its heading has there. No anchor is worked out from a heading, so none can differ from the site's; a page
   whose headings are not the same in both files, or that has no built page, fails the build.
2. **Start-up**: `src/worker.js` is the entry for the host. It imports that file, loads the search index from
   it, and sends itself one request, because the first request of a process costs far more than the later ones.
3. **A request** looks up the index. It reads no file and asks no other server.

`src/server.js` is the same handler without the file: `createDocsHandler(parsedIndex)`.

## What it does not do

- It keeps no state: no session, no cache of a query, no counter.
- It writes no log line. A query or an address is in the answer to its caller and nowhere else. What the host
  itself logs of a request is the host's setting, not this code's.
- `read_kait_page` returns a page that is in the index, or refuses. It fetches nothing, so an address on another
  host, on another path, or with `..` in it finds no page.
- It checks no `Host` or `Origin` header and no token. `scripts/serve.js` binds to 127.0.0.1 and puts the SDK's
  checks for a local server in front; a public host needs its own.

## Tests

```bash
npm test
```

They call the handler's `fetch` in the test's own process, on the fixture in `test/fixture/site`: no port is
opened, and a network request fails the test.

## Check the addresses

```bash
node scripts/addresses.js dist/index.json
```

It prints every address the two tools can return, one a line. Give the list to the site's link check, with
fragments, to see that each opens on the built site.

## Time

```bash
node scripts/measure.js <pages directory> <site address ending with /> [query ...]
```

It prints the time to build the index, to load it, and to answer requests, as wall time and as CPU time of the
process, on the machine it runs on. A host counts CPU time its own way and on other hardware, so these numbers
say nothing certain about a host's limit: try it there.

## Open

- The site does not yet write an `index.md` beside each built page. Until it does, copy the staged Markdown of
  `build/site-sources/docs` into a copy of the built site, `x.md` as `x/index.md`.
- Whether the host allows the index load and the warm-up request at start-up is not known.
- The summary of a section is its first 240 characters, not the lines that matched.
