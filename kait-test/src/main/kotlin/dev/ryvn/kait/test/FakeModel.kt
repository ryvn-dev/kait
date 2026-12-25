package dev.ryvn.kait.test

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.Usage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** One scripted model outcome, consumed in order by [FakeModel] complete/stream calls. Each kind is a plain class: changed copies come from the `with` functions. */
public sealed interface FakeStep {
    /** Scripted assistant reply; streamed as [chunks] when given, else word by word. */
    public class Reply(
        /** Full reply text returned by complete and joined from streamed chunks. */
        public val text: String,
        /** Token usage reported with this reply. */
        public val usage: Usage = Usage(inputTokens = 10, outputTokens = 5),
        /** Finish reason reported with this reply. */
        public val finishReason: FinishReason = FinishReason.Stop,
        /** Refusal text reported alongside [text], or null for none. */
        public val refusal: String? = null,
        /** Explicit stream chunks; null splits [text] by word, empty emits no text chunk. */
        public val chunks: List<String>? = null,
    ) : FakeStep {
        /** Returns a copy with [text] replaced. */
        public fun withText(text: String): Reply = Reply(text, usage, finishReason, refusal, chunks)

        /** Returns a copy with [usage] replaced. */
        public fun withUsage(usage: Usage): Reply = Reply(text, usage, finishReason, refusal, chunks)

        /** Returns a copy with [finishReason] replaced. */
        public fun withFinishReason(finishReason: FinishReason): Reply = Reply(text, usage, finishReason, refusal, chunks)

        /** Returns a copy with [refusal] replaced. */
        public fun withRefusal(refusal: String?): Reply = Reply(text, usage, finishReason, refusal, chunks)

        /** Returns a copy with [chunks] replaced. */
        public fun withChunks(chunks: List<String>?): Reply = Reply(text, usage, finishReason, refusal, chunks)

        override fun equals(other: Any?): Boolean =
            other is Reply &&
                text == other.text &&
                usage == other.usage &&
                finishReason == other.finishReason &&
                refusal == other.refusal &&
                chunks == other.chunks

        override fun hashCode(): Int = listOf(text, usage, finishReason, refusal, chunks).hashCode()

        override fun toString(): String =
            "Reply(text=$text, usage=$usage, finishReason=$finishReason, refusal=$refusal, chunks=$chunks)"
    }

    /** Scripted assistant turn issuing one tool call, or several when [toolCalls] made it. */
    @OptIn(ExperimentalKaitApi::class)
    public class ToolCallStep private constructor(
        /** Tool-call id; null generates call_N. */
        public val id: String?,
        /** Name of the tool the model calls. */
        public val name: String,
        /** Tool-call arguments as a JSON object. */
        public val arguments: JsonObject,
        /** Simulates malformed tool arguments with this parse error, or null for valid arguments. */
        public val argumentsError: String?,
        /** Assistant text accompanying the tool call. */
        public val text: String,
        /** Token usage reported with this turn. */
        public val usage: Usage,
        /** Finish reason reported with this turn. */
        public val finishReason: FinishReason,
        more: List<ToolCallStep>,
    ) : FakeStep {
        /** One call of tool [name]; the reply reports [text], [usage] and [finishReason] with it. */
        public constructor(
            id: String? = null,
            name: String,
            arguments: JsonObject = buildJsonObject { },
            argumentsError: String? = null,
            text: String = "",
            usage: Usage = Usage(inputTokens = 10, outputTokens = 5),
            finishReason: FinishReason = FinishReason.ToolCalls,
        ) : this(id, name, arguments, argumentsError, text, usage, finishReason, emptyList())

        /** The calls this reply makes after its first, in call order; empty for a reply with one call. */
        @ExperimentalKaitApi
        public val moreCalls: List<ToolCallStep> = more

        internal fun withMoreCalls(moreCalls: List<ToolCallStep>): ToolCallStep =
            ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason, moreCalls)

        /** Returns a copy with [id] replaced. */
        public fun withId(id: String?): ToolCallStep =
            ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason, moreCalls)

        /** Returns a copy with [name] replaced. */
        public fun withName(name: String): ToolCallStep =
            ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason, moreCalls)

        /** Returns a copy with [arguments] replaced. */
        public fun withArguments(arguments: JsonObject): ToolCallStep =
            ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason, moreCalls)

        /** Returns a copy with [argumentsError] replaced. */
        public fun withArgumentsError(argumentsError: String?): ToolCallStep =
            ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason, moreCalls)

        /** Returns a copy with [text] replaced. */
        public fun withText(text: String): ToolCallStep =
            ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason, moreCalls)

        /** Returns a copy with [usage] replaced. */
        public fun withUsage(usage: Usage): ToolCallStep =
            ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason, moreCalls)

        /** Returns a copy with [finishReason] replaced. */
        public fun withFinishReason(finishReason: FinishReason): ToolCallStep =
            ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason, moreCalls)

        override fun equals(other: Any?): Boolean =
            other is ToolCallStep &&
                id == other.id &&
                name == other.name &&
                arguments == other.arguments &&
                argumentsError == other.argumentsError &&
                text == other.text &&
                usage == other.usage &&
                finishReason == other.finishReason &&
                moreCalls == other.moreCalls

        override fun hashCode(): Int =
            listOf(id, name, arguments, argumentsError, text, usage, finishReason, moreCalls).hashCode()

        override fun toString(): String =
            "ToolCallStep(id=$id, name=$name, arguments=$arguments, argumentsError=$argumentsError, text=$text, " +
                "usage=$usage, finishReason=$finishReason${if (moreCalls.isEmpty()) "" else ", moreCalls=$moreCalls"})"
    }

    /** Scripted failure: [exception] is thrown as-is from complete, or from stream on collection. */
    public class Error(
        /** Throwable thrown when this step is consumed. */
        public val exception: Throwable,
    ) : FakeStep {
        override fun equals(other: Any?): Boolean = other is Error && exception == other.exception

        override fun hashCode(): Int = exception.hashCode()

        override fun toString(): String = "Error(exception=$exception)"
    }

    /** Factories for common [FakeStep]s. */
    public companion object {
        /** A [Reply] with default usage and finish reason. */
        public fun reply(text: String): FakeStep = Reply(text)

        /** A [Reply] streamed as exactly [chunks], with their concatenation as its text. */
        public fun replyChunks(vararg chunks: String): FakeStep =
            Reply(chunks.joinToString(""), chunks = chunks.toList())

        /** A [ToolCallStep] for [name] with [arguments] and a generated id. */
        public fun toolCall(name: String, arguments: JsonObject = buildJsonObject { }): FakeStep =
            ToolCallStep(name = name, arguments = arguments)

        /**
         * A [ToolCallStep] for [name] with its arguments written as JSON text, such as `{"city":"Oslo"}`. Text that is
         * not a JSON object throws IllegalArgumentException here, while the script is built. To script arguments the
         * model got wrong, use [ToolCallStep.argumentsError].
         */
        public fun toolCall(name: String, argumentsJson: String): FakeStep {
            return ToolCallStep(name = name, arguments = argumentsObject(argumentsJson) { scriptedArguments(name, it, argumentsJson) })
        }

        /**
         * One reply that makes all of [calls], in call order, each written with [toolCall]:
         * `FakeStep.toolCalls(FakeStep.toolCall("book", ...), FakeStep.toolCall("notify", ...))`. The reply's text, usage
         * and finish reason are the first call's.
         *
         * Throws IllegalArgumentException while the script is built for no calls, for a step that is no tool call, and
         * for a later call with a text, usage or finish reason of its own, which one reply cannot report.
         */
        @ExperimentalKaitApi
        public fun toolCalls(vararg calls: FakeStep): FakeStep {
            require(calls.isNotEmpty()) {
                "FakeStep.toolCalls() has no calls. Pass one FakeStep.toolCall(...) for each call of the reply; for a reply " +
                    "without calls use FakeStep.reply(text)."
            }
            val made = calls.flatMapIndexed { index, step ->
                require(step is ToolCallStep) {
                    "FakeStep.toolCalls(...): step ${index + 1} is no tool call: $step. Pass only FakeStep.toolCall(...) " +
                        "steps; what the model says or does next is the next step of the script."
                }
                listOf(step.withMoreCalls(emptyList())) + step.moreCalls
            }
            for (later in made.drop(1)) {
                require(later == ToolCallStep(later.id, later.name, later.arguments, later.argumentsError)) {
                    "FakeStep.toolCalls(...): the later call to \"${later.name}\" has a text, usage or finish reason of its " +
                        "own, and one reply reports each once. Set them on the first call."
                }
            }
            return made.first().withMoreCalls(made.drop(1))
        }

        private fun scriptedArguments(name: String, problem: String, json: String): String =
            "FakeStep.toolCall(\"$name\", ...): the arguments text $problem: $json. Write an object, such as {\"city\":\"Oslo\"}; " +
                "to script arguments the model got wrong, use FakeStep.ToolCallStep(name, argumentsError = ...)."

        /** An [Error] step throwing [exception]. */
        public fun error(exception: Throwable): FakeStep = Error(exception)
    }
}

/** The JSON object [json] holds; other text throws IllegalArgumentException with [refusal] of what is wrong with it. */
internal fun argumentsObject(json: String, refusal: (problem: String) -> String): JsonObject {
    val arguments = try {
        Json.parseToJsonElement(json)
    } catch (e: SerializationException) {
        throw IllegalArgumentException(refusal("is not valid JSON"), e)
    }
    require(!hasUnquotedText(arguments)) { refusal("has text without quotes") }
    require(arguments is JsonObject) { refusal("is not a JSON object") }
    return arguments
}

private val jsonLiteral = Regex("""true|false|null|-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?""")

/** True for a value the parser lets through unquoted that JSON does not, such as `{"city": Oslo}`. */
private fun hasUnquotedText(element: JsonElement): Boolean = when (element) {
    is JsonObject -> element.values.any(::hasUnquotedText)
    is JsonArray -> element.any(::hasUnquotedText)
    is JsonPrimitive -> !element.isString && !jsonLiteral.matches(element.content)
}

/** What [FakeModel] throws for a request its script has no reply for; [verifyWrites] tells it from a failed check. */
internal class ScriptExhaustedError(message: String) : AssertionError(message)

/** A running search as [FakeModel] finds it: [of] names the call to make again for a request of a run, before the script goes on. */
internal class SecondAsk(val of: (runId: String?, request: ModelRequest) -> ToolCall?) : AbstractCoroutineContextElement(SecondAsk) {
    companion object Key : CoroutineContext.Key<SecondAsk> {
        private const val MARK = "_asked_again"

        /** The same call under an id of its own, which tells it from the script's calls also after a restart. */
        fun again(call: ToolCall): ToolCall = call.withId(call.id + MARK)

        fun isIn(reply: Message.Assistant): Boolean = reply.toolCalls.any { it.id.endsWith(MARK) }

        /** [request] as the script knows it: without the calls that were made again and their results. */
        fun leftOutOf(request: ModelRequest): ModelRequest {
            val messages = request.messages
            val kept = messages.filterNot { it is Message.Assistant && isIn(it) || it is Message.ToolOutput && it.toolCallId.endsWith(MARK) }
            if (kept.size == messages.size) return request
            val inThisTurn = messages.takeLastWhile { it !is Message.User }.count { it is Message.Assistant && isIn(it) }
            return request.withMessages(kept).withStep(maxOf(0, request.step - inThisTurn))
        }
    }
}

/**
 * Scripted [ChatModel] for offline tests; records every request in [requests]. Each model call takes the next step,
 * and a call past the last one throws an AssertionError, so the test fails also where it expects an exception of the
 * application. Script one step for each round, so a tool call and then the reply that follows it, and assert that
 * [remainingSteps] is 0 to show the run used the whole script. Prefer [scripted] for plain replies and [ofSteps] for tool
 * calls, errors or usage; use the list constructor when the steps are built as a list, and the handler constructor only
 * when a reply depends on the request. Safe to share across concurrent calls, but scripted steps are then assigned in
 * arrival order and a handler may run concurrently: script calls that run side by side with [byPrompt], and a run that is
 * stopped and resumed with [byRound].
 *
 * In some histories of [verifyWrites] it asks once more for a write whose result it just got, and then goes on with the
 * script. The script and a handler do not see that exchange; [requests] holds it.
 */
@OptIn(ExperimentalKaitApi::class)
public class FakeModel private constructor(
    private val steps: ConcurrentLinkedQueue<FakeStep>?,
    private val handler: (suspend (ModelRequest) -> ModelResponse)?,
    private val chosen: ((ModelRequest) -> FakeStep)? = null,
) : ChatModel {

    /** Provider kind reported in the agent manifest; always `fake`. */
    override val providerKind: String = "fake"

    /** Model consuming [steps] in order, one per complete call or stream collection, across both. */
    public constructor(steps: List<FakeStep>) : this(ConcurrentLinkedQueue(steps), null)

    /** Model answering every call with [handler]; stream derives its chunks from the handler response. */
    public constructor(handler: suspend (ModelRequest) -> ModelResponse) : this(null, handler)

    private val recorded = mutableListOf<ModelRequest>()
    private val toolCallIds = AtomicInteger(0)

    /** Snapshot copy of every request received so far, including failed and exhausted calls; safe to read from any thread. */
    public val requests: List<ModelRequest>
        get() = synchronized(recorded) { recorded.toList() }

    /** Scripted steps no call has taken yet: 0 when the run used the whole script, and always 0 with a handler, [byPrompt] or [byRound]. */
    public val remainingSteps: Int
        get() = steps?.size ?: 0

    /** Records [request], then returns the next scripted step or handler response; throws the scripted exception as-is, or an AssertionError when the script is exhausted. */
    override suspend fun complete(request: ModelRequest): ModelResponse {
        val call = record(request)
        secondAsk(request)?.let { return ModelResponse(Message.Assistant("", listOf(it)), secondAskUsage, FinishReason.ToolCalls) }
        val asked = SecondAsk.leftOutOf(request)
        handler?.let { return it(asked) }
        return when (val step = nextStep(call, asked)) {
            is FakeStep.Reply -> ModelResponse(
                Message.Assistant(step.text),
                step.usage,
                step.finishReason,
            )
                .withRefusal(step.refusal)
            is FakeStep.ToolCallStep -> ModelResponse(
                Message.Assistant(step.text, step.toToolCalls(asked)),
                step.usage,
                step.finishReason,
            )
            is FakeStep.Error -> throw step.exception
        }
    }

    /** Cold flow: records [request] and consumes one step (or invokes the handler) per collection; cancelling collection does not refund the step. */
    override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
        val call = record(request)
        secondAsk(request)?.let {
            emit(ModelChunk(toolCalls = listOf(it), usage = secondAskUsage, finishReason = FinishReason.ToolCalls))
            return@flow
        }
        val asked = SecondAsk.leftOutOf(request)
        if (handler != null) {
            val response = handler(asked)
            if (response.message.text.isNotEmpty()) {
                emit(ModelChunk(textDelta = response.message.text))
            }
            response.refusal?.let { emit(ModelChunk().withRefusalDelta(it)) }
            emit(
                ModelChunk(
                    toolCalls = response.message.toolCalls,
                    usage = response.usage,
                    finishReason = response.finishReason,
                ),
            )
            return@flow
        }
        when (val step = nextStep(call, asked)) {
            is FakeStep.Reply -> {
                val chunks = step.chunks ?: defaultChunks(step.text)
                for (chunk in chunks) emit(ModelChunk(textDelta = chunk))
                step.refusal?.let { emit(ModelChunk().withRefusalDelta(it)) }
                emit(ModelChunk(usage = step.usage, finishReason = step.finishReason))
            }
            is FakeStep.ToolCallStep -> {
                if (step.text.isNotEmpty()) emit(ModelChunk(textDelta = step.text))
                emit(
                    ModelChunk(
                        toolCalls = step.toToolCalls(asked),
                        usage = step.usage,
                        finishReason = step.finishReason,
                    ),
                )
            }
            is FakeStep.Error -> throw step.exception
        }
    }

    /** The call that a running search has this model make again now; null outside of one, and for every other request. */
    private suspend fun secondAsk(request: ModelRequest): ToolCall? {
        val context = currentCoroutineContext()
        return context[SecondAsk]?.of?.invoke(context[KaitRun]?.runId, request)
    }

    private fun record(request: ModelRequest): Int = synchronized(recorded) {
        recorded += request
        recorded.size
    }

    private fun nextStep(call: Int, request: ModelRequest): FakeStep =
        chosen?.invoke(request)
            ?: steps?.poll()
            ?: throw ScriptExhaustedError(
                "FakeModel script exhausted: no step left for model call #$call. Add more scripted steps.",
            )

    /** The calls of this step; a step chosen by its request numbers its ids by the calls the request already holds. */
    private fun FakeStep.ToolCallStep.toToolCalls(request: ModelRequest): List<ToolCall> {
        val earlier = request.messages.filterIsInstance<Message.Assistant>().sumOf { it.toolCalls.size }
        return (listOf(this) + moreCalls).mapIndexed { index, step ->
            ToolCall(
                id = step.id ?: "call_${if (chosen == null) toolCallIds.incrementAndGet() else earlier + index + 1}",
                name = step.name,
                arguments = step.arguments,
                argumentsError = step.argumentsError,
            )
        }
    }

    private fun defaultChunks(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        return text.split(" ").mapIndexed { index, word ->
            if (index == 0) word else " $word"
        }
    }

    /** Factories for scripted [FakeModel]s. */
    public companion object {
        private val secondAskUsage = Usage(inputTokens = 10, outputTokens = 5)

        /** Model replying with [replies] in order, one per call. */
        public fun scripted(vararg replies: String): FakeModel =
            FakeModel(replies.map { FakeStep.Reply(it) })

        /** Model consuming [steps] in order, one per call. */
        public fun ofSteps(vararg steps: FakeStep): FakeModel =
            FakeModel(steps.toList())

        /**
         * Model whose answer depends only on the request: the first of [steps] for a conversation without a reply, the
         * second once the request holds one reply, and so on, counted by its assistant messages. The same request gets
         * the same step again, an [FakeStep.Error] included, so a run that lost a reply when it stopped is answered as
         * before when it resumes, by this model or by a new one with the same steps. With [ofSteps] a resumed run would
         * get the next reply instead.
         *
         * Throws IllegalArgumentException for no steps. A request past the last step throws an AssertionError.
         * Middleware that removes assistant messages from the request changes the count.
         */
        @ExperimentalKaitApi
        public fun byRound(vararg steps: FakeStep): FakeModel {
            require(steps.isNotEmpty()) { "FakeModel.byRound() has no steps. Pass one FakeStep for each model call of the run." }
            val script = steps.toList()
            return FakeModel(steps = null, handler = null, chosen = { request -> script.stepFor(request, "FakeModel.byRound") })
        }

        /**
         * Model with one script for each prompt, so agents that run side by side each get their own replies whichever
         * asks first: `FakeModel.byPrompt("Find flights" to listOf(...), "Find hotels" to listOf(...))`. A request is
         * answered from the first of [scripts] whose text is in one of its system or user messages, compared exactly;
         * within the script the step is chosen as [byRound] chooses it.
         *
         * Throws IllegalArgumentException for no scripts, a blank or repeated text, and a script without steps. A request
         * that holds none of the texts, or is past the last step of its script, throws an AssertionError.
         */
        @ExperimentalKaitApi
        public fun byPrompt(vararg scripts: Pair<String, List<FakeStep>>): FakeModel {
            require(scripts.isNotEmpty()) {
                "FakeModel.byPrompt() has no scripts. Pass \"a text of the prompt\" to listOf(steps) for each agent the model answers."
            }
            val texts = scripts.map { it.first }
            for ((text, steps) in scripts) {
                require(text.isNotBlank()) {
                    "FakeModel.byPrompt(...): a script has a blank text, which every prompt holds. Give each script a text only " +
                        "its prompt has, or use FakeModel.byRound(steps) for one script."
                }
                require(texts.count { it == text } == 1) {
                    "FakeModel.byPrompt(...): \"$text\" has two scripts, and the second would never be used. Put all its steps in one list."
                }
                require(steps.isNotEmpty()) { "FakeModel.byPrompt(...): the script for \"$text\" has no steps. Give it one FakeStep for each model call." }
            }
            val kept = scripts.map { (text, steps) -> text to steps.toList() }
            return FakeModel(
                steps = null,
                handler = null,
                chosen = { request ->
                    val prompt = request.messages.mapNotNull {
                        when (it) {
                            is Message.System -> it.text
                            is Message.User -> it.text
                            else -> null
                        }
                    }
                    val (text, script) = kept.firstOrNull { (text, _) -> prompt.any { text in it } }
                        ?: throw ScriptExhaustedError(
                            "FakeModel.byPrompt has no script for this request: none of ${texts.map { "\"$it\"" }} is in its system " +
                                "or user messages $prompt. Add a script with a text of that prompt.",
                        )
                    script.stepFor(request, "FakeModel.byPrompt script \"$text\"")
                },
            )
        }

        private fun List<FakeStep>.stepFor(request: ModelRequest, script: String): FakeStep {
            val round = request.messages.count { it is Message.Assistant }
            return getOrNull(round)
                ?: throw ScriptExhaustedError(
                    "$script exhausted: the request already holds $round replies and the script has $size " +
                        "step${if (size == 1) "" else "s"}. Add a step for this model call.",
                )
        }
    }
}
