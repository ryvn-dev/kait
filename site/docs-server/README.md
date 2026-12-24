# @ryvn-dev/kait

The documentation of [Kait](https://ryvn-dev.github.io/kait/), the Kotlin library for AI agents, as a read-only
[MCP](https://modelcontextprotocol.io) server for your coding agent.

This package is the docs server. The library itself is on Maven Central: see the
[quickstart](https://ryvn-dev.github.io/kait/quickstart/).

## Use it

Run the command for your client in the root directory of your project. It needs Node.js 22 or newer.

```bash
npx @ryvn-dev/kait@latest mcp init --client claude     # Claude Code: .mcp.json
npx @ryvn-dev/kait@latest mcp init --client cursor     # Cursor: .cursor/mcp.json
npx @ryvn-dev/kait@latest mcp init --client vscode     # VS Code: .vscode/mcp.json
npx @ryvn-dev/kait@latest mcp init --client opencode   # OpenCode: opencode.json
codex mcp add kait -- npx @ryvn-dev/kait@latest mcp    # Codex: ~/.codex/config.toml
```

The [documentation](https://ryvn-dev.github.io/kait/mcp/) has the steps after it, the files it writes, and what to do when
it does not work.

| Tool | Takes | Returns |
|---|---|---|
| `search_kait_docs` | `query`, and `limit` (1 to 20, 5 when left out) | the best sections: page and section title, the address, a short summary |
| `read_kait_page` | `address` of a page of the site, with `#section` for one section | the Markdown of the page or section |

The pages are in the package, and its version is the Kait release they describe. The server opens no network connection,
writes no file and keeps nothing.

Everything below is for people who work on this package in the
[repository](https://github.com/ryvn-dev/kait/tree/main/site/docs-server).

## What it is made of

- `@modelcontextprotocol/server` 2.6.0, the official TypeScript SDK. `src/server.js` makes one factory of server objects
  with the two tools, and both transports use it: `serveStdio` in `src/cli.js`, and `createMcpHandler`, a web-standard
  `fetch(Request)` that builds a new server object for each request and keeps nothing between requests. Both answer a
  client of the 2026-07-28 revision and an older one that begins with `initialize`.
- `minisearch` 7.3.0 for the search, over sections cut at headings of level 1 to 3.
- `zod` 4.6.7 for the arguments of the tools.
- Plain JavaScript modules for Node 22 or newer: no build step and no other dependency. Node 22 is the oldest line that
  Node.js still maintains.

`src/clients.js` has the file and the entry of each client. It adds the entry to the text of a file and leaves the rest,
checks that the result is the old configuration and the entry, and only then writes it.

## The index

A host that limits the CPU time of a request cannot index pages in a request, and a user should not wait for it. So there
are three steps:

1. **Build**: `scripts/build-index.js` reads every `<page>/index.md` under a directory, and `llms.txt`, and writes one
   JSON file: the pages, where their sections are, and the search index. The directory is the site as it was built, which
   has the built `index.html` beside each `index.md`; the anchor of a section is the id its heading has there. No anchor
   is worked out from a heading, so none can differ from the site's; a page whose headings are not the same in both files,
   or that has no built page, fails the build.
2. **Start-up**: `src/cli.js` and `src/worker.js` load that file. `src/worker.js` is the entry for Cloudflare Workers, and
   the file is in its bundle. It sends itself no request to warm up, because Workers refuses that at start-up.
3. **A request** looks up the index. It reads no file and asks no other server.

```bash
npm ci
../../gradlew -p ../.. site
node scripts/build-index.js ../../build/site/kait https://ryvn-dev.github.io/kait/
node src/cli.js mcp                          # over stdio
node scripts/serve.js dist/index.json 8787   # over HTTP, on this machine only
```

## What it does not do

- It keeps no state: no session, no cache of a query, no counter.
- It writes no log line of a query or an address. The stdio server says on stderr that a message was not understood, without
  its text. What a host itself logs of a request is the host's setting, not this code's.
- `read_kait_page` returns a page that is in the index, or refuses. It fetches nothing, so an address on another
  host, on another path, or with `..` in it finds no page.
- The HTTP handler checks no `Host` or `Origin` header and no token. `scripts/serve.js` binds to 127.0.0.1 and puts the
  SDK's checks for a local server in front; a public host needs its own.

## Tests

```bash
npm test
```

They run the handler's `fetch` in the test's own process and the command `kait` in processes of its own, on the fixture in
`test/fixture/site`. A request to a network fails them. They also check the files of the package, that its version is the
one in the root `build.gradle.kts`, and that `docs/mcp.md` shows what the command writes.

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

## Publishing

The package has the version of the Kait release. When the root `build.gradle.kts` gets a new version, set it here too:

```bash
npm version <version> --no-git-tag-version
```

On release day, from the commit of the release, with JDK 21 and Python 3.11 or newer:

```bash
npm ci
npm run build-package
```

This builds the site, builds the index from it, runs the tests and packs `dist/ryvn-dev-kait-<version>.tgz`. Then it tries the
tarball as a user will: a registry on this machine serves it as `@ryvn-dev/kait@latest`, `npx` sets up a client in an empty directory,
and the server that this client would start answers a search. It publishes nothing.

Publish the tarball by hand. The npm account needs two-factor authentication:

```bash
npm login
npm publish dist/ryvn-dev-kait-<version>.tgz --tag latest
npx @ryvn-dev/kait@latest --version
```

npm refuses a version such as `0.3.0-alpha.1` without `--tag`, and `npx @ryvn-dev/kait@latest` finds only what has the
tag `latest`. A published version cannot be changed or used again, not even after it was removed.

The name has the scope `@ryvn-dev` because npm refuses the name `kait` alone as too close to other names. A scoped
package is private unless it is published as public: `publishConfig` in `package.json` says public.

Publish the package before the site: the site's page about this server tells people to run it. The hosted server is
deployed separately, with the same `dist/index.json`.

## Open

- The summary of a section is its first 240 characters, not the lines that matched.
