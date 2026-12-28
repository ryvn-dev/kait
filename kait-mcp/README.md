# kait-mcp

Experimental: any of it may change in a minor release, and it needs an opt-in to `ExperimentalKaitApi`.

Use the tools of an MCP server in a Kait agent, and offer Kait tools to MCP clients, on the official MCP Kotlin SDK. An
imported tool is a write tool that is denied until your `allow` check says yes, unless your code lists it in `readOnly`.

## Add it

At the version of your other Kait modules. It is on Maven Central from 0.3.0-alpha.1 and is not part of `kait`.

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:$kaitVersion")
    implementation("io.github.ryvn-dev:kait-mcp:$kaitVersion")
}
```

- Your build needs a Kotlin 2.3 compiler or newer
  ([why](../docs/compatibility.md#kait-mcp-needs-kotlin-23)).
- It brings the MCP Kotlin SDK 0.17.0, client and server. That SDK is a 0.x library: keep this version, and upgrade it
  together with `kait-mcp`.
- The transport, its Ktor engine and OAuth are your application's. Over HTTP, build the client with `kaitMcpTimeouts`, or
  Ktor's CIO engine ends a call after 15 seconds
  ([how long a call may take](../docs/guide/tools.md#how-long-an-imported-call-may-take)).

## Smallest use

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/mcp/McpImport.kt#mcp-import -->
```kotlin
import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.mcp.mcpTools
import io.modelcontextprotocol.kotlin.sdk.client.Client

@OptIn(ExperimentalKaitApi::class)
suspend fun bookingAgent(client: Client, model: ChatModel): Agent<Unit> {
    val imported = mcpTools<Unit>(
        client,
        expose = setOf("search_hotels", "create_booking"),
        readOnly = setOf("search_hotels"),
    ) { name, arguments, _ -> ToolDecision.Deny("confirm first: $name") }
    return createAgent {
        this.model = model
        tools { addAll(imported) }
    }
}
```

`client` is connected already. Pinning the tools you reviewed, approval by a person, and exporting your own tools with
`Server.kaitTools`: [MCP tools](../docs/guide/tools.md#mcp-tools-experimental).
