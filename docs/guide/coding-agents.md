# Use Kait with a coding agent

Your coding agent can read this documentation while it writes code, instead of relying on what it remembers. Add one
entry to its settings. The entry gives read access to public pages. It needs no account and no key.

The server at this address is run by GitMCP, not by the Kait project. It reads the public pages of the documentation site,
and it sees what your agent asks it. If you do not want that, [do it without a server](#without-mcp).

## Claude Code

```bash
claude mcp add --transport http kait-docs https://ryvn-dev.gitmcp.io/kait
```

To share it with your team, add `--scope project`. That writes this `.mcp.json` into the project:

```json
{
  "mcpServers": {
    "kait-docs": { "type": "http", "url": "https://ryvn-dev.gitmcp.io/kait" }
  }
}
```

## Cursor

Put this in `.cursor/mcp.json` in your project, or in `~/.cursor/mcp.json` for all projects:

```json
{
  "mcpServers": {
    "kait-docs": { "url": "https://ryvn-dev.gitmcp.io/kait" }
  }
}
```

## Codex

```bash
codex mcp add kait-docs --url https://ryvn-dev.gitmcp.io/kait
```

Or add this to `~/.codex/config.toml`:

```toml
[mcp_servers.kait-docs]
url = "https://ryvn-dev.gitmcp.io/kait"
```

## Try it

Ask your agent: "Use kait-docs. What does KAIT-E133 mean, and what do I do about it?" The answer should say what
[the error reference](../errors.md#kait-e133) says.

## Without MCP

- [llms.txt](https://ryvn-dev.github.io/kait/llms.txt) is a short list of every page, with a first agent and a first tool.
  Give your agent its address: "Read https://ryvn-dev.github.io/kait/llms.txt first and follow the links you need."
- Every page is also plain Markdown: add `index.md` to its address, as in
  `https://ryvn-dev.github.io/kait/guide/tools/index.md`.
- After 0.2.0-alpha.2 every jar holds its module's public API as text, so your agent can read the API of the version you
  use from the dependency itself: [where it is](../modules.md#modules).
- On the site, the row above the title of a page copies its Markdown or opens a conversation about it.

These pages describe the release named at the top of the site, not the `main` branch.
