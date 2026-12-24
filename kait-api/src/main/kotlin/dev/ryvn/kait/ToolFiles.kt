package dev.ryvn.kait

import kotlinx.coroutines.currentCoroutineContext
import java.io.InputStream
import java.nio.file.Path
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Experimental: keeps the file at [path] for the run this tool handler runs in and returns the part that names it; put
 * the part in the `parts` of the [ToolContent] the handler returns. The bytes go to the agent's file store and into no
 * message. [name] is the path's file name unless given, and [mediaType] is read from the first bytes unless given. A file
 * over a limit of the agent throws [ToolException], which the model reads as the tool's error; outside a tool handler
 * it throws KAIT-E248.
 */
@ExperimentalKaitApi
public suspend fun toolFile(path: Path, name: String? = null, mediaType: String? = null): FileContentPart =
    toolFiles().keep(path, name, mediaType)

/** Experimental: keeps what [stream] gives, read to its end and not closed, as [toolFile] of a path does. */
@ExperimentalKaitApi
public suspend fun toolFile(stream: InputStream, name: String? = null, mediaType: String? = null): FileContentPart =
    toolFiles().keep(stream, name, mediaType)

/** Experimental: keeps [bytes] as [toolFile] of a path does. */
@ExperimentalKaitApi
public suspend fun toolFile(bytes: ByteArray, name: String? = null, mediaType: String? = null): FileContentPart =
    toolFiles().keep(bytes, name, mediaType)

/**
 * Experimental: what [toolFile] hands a file to. A runtime puts one in the coroutine context of each tool handler it
 * calls; an application does not make one.
 */
@ExperimentalKaitApi
@SubclassOptInRequired(ExperimentalKaitApi::class)
public abstract class ToolFiles : AbstractCoroutineContextElement(Key) {
    /** Keeps the file at [path] under the handler's run and returns its part. */
    public abstract suspend fun keep(path: Path, name: String?, mediaType: String?): FileContentPart

    /** Keeps what [stream] gives under the handler's run and returns its part. */
    public abstract suspend fun keep(stream: InputStream, name: String?, mediaType: String?): FileContentPart

    /** Keeps [bytes] under the handler's run and returns their part. */
    public abstract suspend fun keep(bytes: ByteArray, name: String?, mediaType: String?): FileContentPart

    /** Coroutine-context key for the element. */
    public companion object Key : CoroutineContext.Key<ToolFiles>
}

@OptIn(ExperimentalKaitApi::class)
private suspend fun toolFiles(): ToolFiles = currentCoroutineContext()[ToolFiles] ?: throw KaitConfigurationException(
    "KAIT-E248",
    "toolFile was called outside a tool handler of an agent's run, so there is no run to keep the file under and nothing " +
        "was kept. Call it in the handler of a readTool or writeTool that the agent runs, on the handler's own coroutine " +
        "or one started in it, and return the part with ToolContent(text).withParts(listOf(part)).",
)
