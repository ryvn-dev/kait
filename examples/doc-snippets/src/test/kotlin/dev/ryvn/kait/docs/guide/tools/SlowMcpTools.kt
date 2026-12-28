package dev.ryvn.kait.docs.guide.tools

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Tool
import dev.ryvn.kait.mcp.kaitMcpTimeouts
import dev.ryvn.kait.mcp.mcpTools
import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.SSE
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttp
import kotlin.time.Duration.Companion.minutes

// region slow-mcp-tools
@OptIn(ExperimentalKaitApi::class)
suspend fun reportTools(url: String): List<Tool> {
    val http = HttpClient {
        install(SSE)
        kaitMcpTimeouts(longest = 5.minutes)
    }
    return mcpTools<Unit>(http.mcpStreamableHttp(url), readOnly = setOf("build_report"), callTimeout = 5.minutes)
}
// endregion
