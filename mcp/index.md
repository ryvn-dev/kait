# MCP server

> Kait 0.3.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

The docs server lets your coding agent search this documentation and read its pages while it writes code. One command
adds it to your project.

This page is about the agent that helps you write code. To give an agent that you build the tools of an MCP server, see
[MCP tools](https://ryvn-dev.github.io/kait/guide/tools/index.md#mcp-tools-experimental).

## Quick start

You need [Node.js](https://nodejs.org) 22 or newer. Run the command for your client in the root directory of your
project. To write the file by hand, see [Configuration](#configuration).

### Claude Code

```bash
npx @ryvn-dev/kait@latest mcp init --client claude
```

Start Claude Code in that directory and approve the `kait` server when it asks. `/mcp` shows that it is connected. Then
type:

```text
Search the Kait docs, then write a tool that reads an order by its id.
```

### Cursor

```bash
npx @ryvn-dev/kait@latest mcp init --client cursor
```

Open the project in Cursor. Open **Customize** in the sidebar and see that the `kait` server is on. Then type:

```text
Search the Kait docs, then write a tool that reads an order by its id.
```

### VS Code

```bash
npx @ryvn-dev/kait@latest mcp init --client vscode
```

Open the project in VS Code. Run **MCP: List Servers** from the Command Palette, select `kait` and start it. Then type
in the chat:

```text
Search the Kait docs, then write a tool that reads an order by its id.
```

### Codex

```bash
codex mcp add kait -- npx @ryvn-dev/kait@latest mcp
```

This is Codex's own command, because Codex keeps its servers in your home directory. Start Codex again. `/mcp` shows that
the server is connected. Then type:

```text
Search the Kait docs, then write a tool that reads an order by its id.
```

### OpenCode

```bash
npx @ryvn-dev/kait@latest mcp init --client opencode
```

Start OpenCode in that directory. `opencode mcp list` shows that the server is connected. Then type:

```text
Search the Kait docs, then write a tool that reads an order by its id.
```

## At a glance

| To | Remember |
|---|---|
| [Know what the server does](#what-it-is) | It has two tools, and both only read. |
| [Write the file by hand](#configuration) | Each client has a file of its own. |
| [Go without Node.js](#the-hosted-server) | The hosted server has the same two tools over HTTP. What your agent asks goes over the network. |
| [Use a server of another project](#context7) | Context7 and GitMCP read the `main` branch, which can be ahead of your release. |
| [Try a prompt](#example-prompts) | When the agent answers from memory, add "use the kait server". |
| [Fix an error](#troubleshooting) | Each entry shows the message you see. |

## What it is

The [Model Context Protocol](https://modelcontextprotocol.io) (MCP) is how a coding agent calls tools that are not built
into it. This server has two, and both only read:

| Tool | What it returns |
|---|---|
| `search_kait_docs` | the sections that match some words, each with its title, its address and its first lines |
| `read_kait_page` | the Markdown of one page, or of one section, by its address |

- It runs on your machine. Your client starts it as a process and talks to it over stdin and stdout.
- It reads only the pages that are in the package. It opens no network connection and writes no file.
- `npx` itself asks the npm registry for the newest version when your client starts the server.
- The package has the version of the Kait release that its pages describe. To stay on one release, write that version in
  place of `latest`.

## Configuration

- The command writes the files below.
- Everything else in a file stays as it is.
- A second run changes nothing.
- A file that is not valid JSON is refused and not changed.

### Claude Code: `.mcp.json`

```json
{
  "mcpServers": {
    "kait": {
      "command": "npx",
      "args": ["@ryvn-dev/kait@latest", "mcp"]
    }
  }
}
```

Commit this file to share the server with your team.

### Cursor: `.cursor/mcp.json`

```json
{
  "mcpServers": {
    "kait": {
      "command": "npx",
      "args": ["@ryvn-dev/kait@latest", "mcp"]
    }
  }
}
```

### VS Code: `.vscode/mcp.json`

```json
{
  "servers": {
    "kait": {
      "type": "stdio",
      "command": "npx",
      "args": ["@ryvn-dev/kait@latest", "mcp"]
    }
  }
}
```

VS Code hands this server on to Copilot sessions in the editor. For Copilot without the editor, use the `.mcp.json` that
the [VS Code documentation](https://code.visualstudio.com/docs/agents/reference/mcp-configuration) describes.

### Codex: `~/.codex/config.toml`

```toml
[mcp_servers.kait]
command = "npx"
args = ["@ryvn-dev/kait@latest", "mcp"]
```

`npx @ryvn-dev/kait@latest mcp init --client codex` prints these lines and writes no file.

### OpenCode: `opencode.json`

```json
{
  "$schema": "https://opencode.ai/config.json",
  "mcp": {
    "kait": {
      "type": "local",
      "command": ["npx", "@ryvn-dev/kait@latest", "mcp"],
      "enabled": true
    }
  }
}
```

A project that has an `opencode.jsonc` and no `opencode.json` keeps its file, and the entry goes there.

## Other ways

[Without MCP](https://ryvn-dev.github.io/kait/guide/coding-agents/index.md#without-mcp), your agent can read the same pages as plain Markdown.

### The hosted server

The same two tools over HTTP, for a machine without Node.js. The Kait project runs this server on Cloudflare Workers. What
your agent asks goes to it over the network, and the server writes no log of it.

For Claude Code and Codex:

```bash
claude mcp add --transport http kait https://kait-docs.ryvn-dev.workers.dev/mcp
codex mcp add kait --url https://kait-docs.ryvn-dev.workers.dev/mcp
```

For Cursor, in `.cursor/mcp.json`:

```json
{
  "mcpServers": {
    "kait": { "url": "https://kait-docs.ryvn-dev.workers.dev/mcp" }
  }
}
```

For VS Code, in `.vscode/mcp.json`:

```json
{
  "servers": {
    "kait": { "type": "http", "url": "https://kait-docs.ryvn-dev.workers.dev/mcp" }
  }
}
```

For OpenCode, in `opencode.json`:

```json
{
  "mcp": {
    "kait": { "type": "remote", "url": "https://kait-docs.ryvn-dev.workers.dev/mcp", "enabled": true }
  }
}
```

### Context7

[Context7](https://context7.com) is a service with the documentation of many libraries. Kait is listed there as
`/ryvn-dev/kait`. If your agent already has the Context7 server, ask it for that library: "Use Context7, library
`/ryvn-dev/kait`." It reads the `main` branch, which can be ahead of the release you use. Context7 runs it, not the Kait
project, and sees what your agent asks.

### GitMCP

[GitMCP](https://gitmcp.io) makes a server from any public GitHub repository. The one for Kait is
`https://gitmcp.io/ryvn-dev/kait`; use it in place of the address of the hosted server. It reads the `main` branch, which
can be ahead of the release you use. GitMCP runs it, not the Kait project, and sees what your agent asks.

## Example prompts

- "Write a Kait tool that cancels an order. Use the idempotency key, so that a repeated call does not cancel twice."
- "My run failed with KAIT-E133. Look it up in the Kait docs and tell me what to change."
- "Put a cap on what one run of this agent may cost."
- "Write a test for this agent that needs no network and no API key."
- "Make the refund tool wait until a person approves it, and show me how to resume the run."

When the agent answers from memory, add "use the kait server" to the prompt.

## Troubleshooting

### The file is not valid JSON

```text
/home/you/project/.mcp.json is not valid JSON (line 2 column 3). Nothing was changed.
```

The file has a mistake at that place. In `.mcp.json` and `.cursor/mcp.json` a comment is one too. Correct the file and run
the command again, or copy the entry that the command prints into it.

### There is already a server named kait

```text
/home/you/project/.mcp.json already has a different server named kait. Nothing was changed.
```

The file has an entry `kait` that starts something else, such as the hosted server. Remove or rename that entry and run
the command again.

### Claude Code says "Pending approval"

```text
kait: npx @ryvn-dev/kait@latest mcp - ⏸ Pending approval (run `claude` here and approve when asked)
```

`claude mcp list` prints this until you have approved the server. Start `claude` in the project and approve it. When you
rejected it before, run `claude mcp reset-project-choices` first.

### Claude Code says "Connection closed"

```text
kait: npx @ryvn-dev/kait@latest mcp - ✘ Failed to connect — CONNECTION_CLOSED: Connection closed
```

The server ended before it answered. Run `npx @ryvn-dev/kait@latest --version` in a terminal to see why:

- `npm error code E404`: your npm registry does not have the package. This can happen with the registry of a company.
- `npm error code ECONNREFUSED`: npm does not reach your registry. Check the network and npm's proxy settings.

[The hosted server](#the-hosted-server) needs no npm registry.
