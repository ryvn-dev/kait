# @ryvn-dev/kait

The documentation of [Kait](https://ryvn-dev.github.io/kait/), the Kotlin library for AI agents, as a read-only
[MCP](https://modelcontextprotocol.io) server on your machine. Your coding agent searches it and reads its pages while it
writes code.

This package is the docs server. The library itself is on Maven Central: see the
[quickstart](https://ryvn-dev.github.io/kait/quickstart/).

## Set up your client

You need [Node.js](https://nodejs.org) 22 or newer. Run this in the root directory of your project, with the name of your
client:

```bash
npx @ryvn-dev/kait@latest mcp init --client claude
```

| Client | Name | File it writes |
|---|---|---|
| Claude Code | `claude` | `.mcp.json` |
| Cursor | `cursor` | `.cursor/mcp.json` |
| VS Code | `vscode` | `.vscode/mcp.json` |
| OpenCode | `opencode` | `opencode.json`, or the `opencode.jsonc` that is there |
| Codex | `codex` | none: it prints the lines for `~/.codex/config.toml` |

It adds an entry named `kait` and leaves the rest of the file as it is. Codex has a command of its own for this:

```bash
codex mcp add kait -- npx @ryvn-dev/kait@latest mcp
```

Start your client again, approve the server if it asks, and type: "Search the Kait docs for how to retry a write tool."

## What your client runs

```bash
npx @ryvn-dev/kait@latest mcp
```

This is the server, on stdin and stdout. Your client starts it from the entry, so you do not run it yourself. It has two
tools:

| Tool | Takes | Returns |
|---|---|---|
| `search_kait_docs` | `query`, and `limit` (1 to 20, 5 when left out) | the best sections: page and section title, the address, a short summary |
| `read_kait_page` | `address` of a page of the site, with `#section` for one section | the Markdown of the page or section |

## What it sends, and where

- The pages are in the package. The server opens no network connection, writes no file and keeps nothing: no log of what was
  asked, no count.
- It answers your client and nobody else. What your client does with an answer, such as sending it to its model, is up to
  the client.
- `npx` asks your npm registry for the newest version each time your client starts the server.

The version of the package is the Kait release that its pages describe. To stay on one release, write that version in place
of `latest`.

## Remove it

Delete the entry `kait` from the file in the table. For Codex, run `codex mcp remove kait`. Nothing else was added to your
project; the package itself is in npm's cache.

## Documentation

- [MCP server](https://ryvn-dev.github.io/kait/mcp/): the steps for each client, the files, the hosted server for a machine
  without Node.js, and what to do when it does not work.
- [All of Kait's documentation](https://ryvn-dev.github.io/kait/).
- [The source of this package](https://github.com/ryvn-dev/kait/tree/main/site/docs-server) and
  [how to work on it](https://github.com/ryvn-dev/kait/blob/main/site/docs-server/CONTRIBUTING.md).
  [Report a problem](https://github.com/ryvn-dev/kait/issues).
