# Working on the docs server

This directory is the npm package `@ryvn-dev/kait` and the hosted server on Cloudflare Workers. `README.md` is the page
of the package on npm, for the people who use it. This file is for the people who change it, and is not in the package.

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
one in the root `build.gradle.kts`, and that `README.md` and `docs/mcp.md` show what the command does and writes.

## Try the package

```bash
npm run build-package
```

This builds the site, builds the index from it, runs the tests and packs `dist/ryvn-dev-kait-<version>.tgz`. It needs JDK 21
and Python 3.11 or newer. Then it tries the tarball as a user will: a registry on this machine serves it as
`@ryvn-dev/kait@latest`, `npx` sets up a client in an empty directory, and the server that this client would start answers
a search. It publishes nothing. To try a tarball again:

```bash
node scripts/try-package.js dist/ryvn-dev-kait-<version>.tgz
```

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

## The hosted server

The same two tools over HTTP, for people without Node.js: `src/worker.js` with the settings in `wrangler.jsonc`. It is
deployed separately, with the same `dist/index.json`, by the owner of the Cloudflare account:

```bash
npx wrangler deploy --dry-run   # builds the bundle and prints its size
npx wrangler login
npx wrangler deploy
```

## Open

- The summary of a section is its first 240 characters, not the lines that matched.
