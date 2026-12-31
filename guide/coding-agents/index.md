# Use Kait with a coding agent

> Kait 0.4.0-alpha.2. All pages: https://ryvn-dev.github.io/kait/llms.txt

Your coding agent can read this documentation while it writes code, instead of relying on what it remembers.

## With the docs server

Run this in your project, with the name of your client: `claude`, `cursor`, `vscode`, `codex` or `opencode`.

```bash
npx @ryvn-dev/kait@latest mcp init --client claude
```

It adds a server that searches these pages and returns them. The server runs on your machine and needs no account and no
key. [MCP server](https://ryvn-dev.github.io/kait/mcp/index.md) has the steps for each client.

Without Node.js, use the server that the Kait project hosts, at this address:

```text
https://kait-docs.ryvn-dev.workers.dev/mcp
```

[The hosted server](https://ryvn-dev.github.io/kait/mcp/index.md#the-hosted-server) shows where the address goes for each client.

## One prompt to paste

For a service that exists, on any framework, paste this in its project. It uses `verifyEffects` (experimental):

> Add a stop test to this service with `verifyEffects` from `io.github.ryvn-dev:kait-test`, or `VerifyEffects` in Java. Read
> <https://ryvn-dev.github.io/kait/quickstart/index.md>, "Test the service you already have", first. When Quarkus or Spring
> Boot opens the connections, read <https://ryvn-dev.github.io/kait/guide/quarkus-spring-boot/index.md> too. Add Kait to the
> scope of the tests only. Write one test for one call that changes the database, run it, and show me what the report says
> after "Found" and "What to do". Do not change the service before I have seen that. Then repair the service, not the test,
> and keep the history with `keep(...)`.

To build an agent, paste this:

> Add Kait (`io.github.ryvn-dev:kait`) to this Gradle project and write a first agent. Read
> <https://ryvn-dev.github.io/kait/llms.txt> first and follow the links you need.

## Try it

Ask your agent: "Use the kait server. What does KAIT-E133 mean, and what do I do about it?" The answer should say what
[the error reference](https://ryvn-dev.github.io/kait/errors/index.md#kait-e133) says.

## Without MCP

- [llms.txt](https://ryvn-dev.github.io/kait/llms.txt) is a short list of every page, with a first agent and a first tool.
  Give your agent its address: "Read https://ryvn-dev.github.io/kait/llms.txt first and follow the links you need."
- Every page is also plain Markdown: add `index.md` to its address, as in
  `https://ryvn-dev.github.io/kait/guide/tools/index.md`.
- From 0.3.0-alpha.1 every jar holds its module's public API as text, so your agent can read the API of the version you
  use from the dependency itself: [where it is](https://ryvn-dev.github.io/kait/modules/index.md#modules).
- On the site, the row above the title of a page copies its Markdown or opens a conversation about it.

> **Note:** These pages describe the release named at the top of the site, not the `main` branch.
