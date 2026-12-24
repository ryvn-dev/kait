package dev.ryvn.kait

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

/**
 * Experimental: what a tool returns when a text is not all it has to give. A handler returns one through
 * `readTool<Input, ToolContent>` or `writeTool<Input, ToolContent>`:
 *
 * ```
 * readTool<Search, ToolContent>("search", "Searches the contracts.") { input ->
 *     val page = index.search(input.query, input.offset)
 *     ToolContent(page.text)
 *         .withArtifact("sources", page.sources)
 *         .withNext("search", input.copy(offset = input.offset + page.size))
 * }
 * ```
 *
 * The model gets [text] and [parts]. The application gets those and [artifacts], from [RunToolCall.content] of the run's
 * result. [next] is where the rest is. A plain class: changed copies come from the `with` functions.
 */
@ExperimentalKaitApi
public class ToolContent private constructor(
    /** Text the model reads. */
    public val text: String,
    /** Content beside the text, for a model whose provider module sends such parts; `kait-openai` sends the text alone. */
    public val parts: List<ContentPart>,
    /**
     * Data for the application, such as the sources a search found. Kait never puts it in a message, so the model does
     * not see it. With an execution store, the artifacts of a turn's call are stored with the call.
     */
    public val artifacts: List<ToolArtifact>,
    /**
     * The call that reads on where this content stops, or null when there is no more. Kait tells the model in one sentence
     * after the [text]. The tool's checks run on that call as on any other.
     */
    public val next: NextToolCall?,
) {
    /** Content of [text] alone, the same as a handler that returns the string. */
    public constructor(text: String) : this(text, emptyList(), emptyList(), null)

    /** Returns a copy with [text] replaced. */
    public fun withText(text: String): ToolContent = ToolContent(text, parts, artifacts, next)

    /** Returns a copy with [parts] replaced. */
    public fun withParts(parts: List<ContentPart>): ToolContent = ToolContent(text, parts, artifacts, next)

    /** Returns a copy with all [artifacts] replaced; [withArtifact] adds one. */
    public fun withArtifacts(artifacts: List<ToolArtifact>): ToolContent = ToolContent(text, parts, artifacts, next)

    /** Returns a copy with [next] replaced. */
    public fun withNext(next: NextToolCall?): ToolContent = ToolContent(text, parts, artifacts, next)

    /** Returns a copy that reads on with a call of [toolName] with [input], which must be `@Serializable` and encode as an object. */
    public inline fun <reified Input> withNext(toolName: String, input: Input): ToolContent =
        withNext(NextToolCall(toolName, encodeNextInput(serializer<Input>(), toolName, input)))

    /** Returns a copy with [value], which must be `@Serializable`, added to the [artifacts] as [name]. */
    public inline fun <reified T> withArtifact(name: String, value: T): ToolContent =
        withArtifacts(artifacts + ToolArtifact(name, encodeContentValue(serializer<T>(), value)))

    /**
     * The first artifact called [name], decoded as [T], or null when there is none. Fields that [T] does not have are
     * ignored; a value that does not fit [T] throws `SerializationException`.
     */
    public inline fun <reified T> artifact(name: String): T? =
        artifacts.firstOrNull { it.name == name }?.let { decodeContentValue(serializer<T>(), it.value) }

    override fun equals(other: Any?): Boolean =
        other is ToolContent &&
            text == other.text &&
            parts == other.parts &&
            artifacts == other.artifacts &&
            next == other.next

    override fun hashCode(): Int = listOf(text, parts, artifacts, next).hashCode()

    override fun toString(): String = "ToolContent(text=$text, parts=$parts, artifacts=$artifacts, next=$next)"
}

/**
 * Experimental: one piece of data a tool hands to the application beside what the model reads. A plain class: changed
 * copies come from the `with` functions.
 */
@ExperimentalKaitApi
public class ToolArtifact(
    /** What the application finds it by, such as `sources`. */
    public val name: String,
    /** The data as JSON. */
    public val value: JsonElement,
) {
    /** Returns a copy with [name] replaced. */
    public fun withName(name: String): ToolArtifact = ToolArtifact(name, value)

    /** Returns a copy with [value] replaced. */
    public fun withValue(value: JsonElement): ToolArtifact = ToolArtifact(name, value)

    override fun equals(other: Any?): Boolean = other is ToolArtifact && name == other.name && value == other.value

    override fun hashCode(): Int = listOf(name, value).hashCode()

    override fun toString(): String = "ToolArtifact(name=$name, value=$value)"
}

/**
 * Experimental: the call that reads on where a [ToolContent] stops. A plain class: changed copies come from the `with`
 * functions.
 */
@ExperimentalKaitApi
public class NextToolCall(
    /** Name of the tool to call, often the one that returned the content. */
    public val toolName: String,
    /** Arguments to call it with, such as the same query from a later offset. */
    public val arguments: JsonObject,
) {
    /** Returns a copy with [toolName] replaced. */
    public fun withToolName(toolName: String): NextToolCall = NextToolCall(toolName, arguments)

    /** Returns a copy with [arguments] replaced. */
    public fun withArguments(arguments: JsonObject): NextToolCall = NextToolCall(toolName, arguments)

    override fun equals(other: Any?): Boolean =
        other is NextToolCall && toolName == other.toolName && arguments == other.arguments

    override fun hashCode(): Int = listOf(toolName, arguments).hashCode()

    override fun toString(): String = "NextToolCall(toolName=$toolName, arguments=$arguments)"
}

private val contentJson = Json { ignoreUnknownKeys = true }

/** Not for direct use: [ToolContent.withArtifact] calls it, so it stays in the binary interface. */
@PublishedApi
internal fun <T> encodeContentValue(serializer: KSerializer<T>, value: T): JsonElement {
    // numbersAsWritten returns the same kind of JSON element it is given.
    @Suppress("UNCHECKED_CAST")
    val written = if (value is JsonElement) numbersAsWritten(value) as T else value
    return contentJson.encodeToJsonElement(serializer, written)
}

/** Not for direct use: [ToolContent.artifact] calls it, so it stays in the binary interface. */
@PublishedApi
internal fun <T> decodeContentValue(serializer: KSerializer<T>, value: JsonElement): T =
    contentJson.decodeFromJsonElement(serializer, value)

/** Not for direct use: [ToolContent.withNext] calls it, so it stays in the binary interface. */
@PublishedApi
internal fun <Input> encodeNextInput(serializer: KSerializer<Input>, toolName: String, input: Input): JsonObject =
    requireNotNull(encodeContentValue(serializer, input) as? JsonObject) {
        "The input of the next call of tool '$toolName' does not encode as a JSON object. Pass the tool's input class or a JsonObject."
    }
