@file:OptIn(ExperimentalKaitApi::class)

package floor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolAdmission
import dev.ryvn.kait.mcp.kaitTools
import dev.ryvn.kait.mcp.mcpTools
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class Hotel(val hotel: String)

private object Probe

fun metadataVersion(type: Class<*>): String =
    type.getAnnotation(Metadata::class.java)?.metadataVersion?.joinToString(".")
        ?: error("${type.name} carries no kotlin.Metadata annotation.")

/** One end of a connection inside this process: what it sends reaches [peer] as the JSON text a real connection carries. */
private class Wire : Transport {
    lateinit var peer: Wire
    private var receive: suspend (JSONRPCMessage) -> Unit = {}

    override suspend fun start() = Unit

    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
        val text = McpJson.encodeToString(JSONRPCMessage.serializer(), message)
        peer.receive(McpJson.decodeFromString(JSONRPCMessage.serializer(), text))
    }

    override suspend fun close() = Unit

    override fun onClose(block: () -> Unit) = Unit

    override fun onError(block: (Throwable) -> Unit) = Unit

    override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) {
        receive = block
    }
}

suspend fun main(args: Array<String>) {
    val compiler = args.singleOrNull() ?: error("Pass the consumer Kotlin version as the only argument.")
    val ownMetadata = metadataVersion(Probe::class.java)
    check(ownMetadata.split('.').take(2) == compiler.split('.').take(2)) {
        "This consumer was compiled with metadata $ownMetadata, not by Kotlin $compiler; check -PconsumerKotlin and kotlin-mcp-consumer-floor."
    }

    val server = Server(
        Implementation(name = "rooms", version = "1.0.0"),
        ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools())),
    )
    server.kaitTools(Unit) {
        readTool<Hotel>("rooms", "Reads the free rooms of a hotel.") { input -> "3 rooms at ${input.hotel}" }
    }
    val (near, far) = Wire() to Wire()
    near.peer = far
    far.peer = near
    server.createSession(far)
    val client = Client(Implementation(name = "floor", version = "1.0.0"))
    client.connect(near)

    val rooms = mcpTools<Unit>(client, readOnly = setOf("rooms")).single()
    val admitted = rooms.admit(buildJsonObject { put("hotel", "h1") }, Unit) as ToolAdmission.Admitted
    val read = admitted.execute("floor:0:0")
    check(read == "3 rooms at h1") { "Unexpected result of the imported tool: $read" }

    println(
        "kait-mcp import compiled by Kotlin $compiler (metadata $ownMetadata) against kait-mcp metadata " +
            "${metadataVersion(Class.forName("dev.ryvn.kait.mcp.McpToolsKt"))}, kotlin-stdlib ${KotlinVersion.CURRENT} at run time, " +
            "Java ${Runtime.version().feature()}: $read",
    )
    client.close()
}
