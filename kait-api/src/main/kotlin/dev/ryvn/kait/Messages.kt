@file:OptIn(ExperimentalKaitApi::class, ExperimentalSerializationApi::class)

package dev.ryvn.kait

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** One conversation message: system, user, assistant, or tool result. Each kind is a plain class: changed copies come from the `with` functions. */
@Serializable
public sealed interface Message {
    /** System instruction message. */
    @Serializable
    public class System(
        /** Instruction text sent to the model. */
        public val text: String,
    ) : Message {
        override fun equals(other: Any?): Boolean = other is System && text == other.text

        override fun hashCode(): Int = text.hashCode()

        override fun toString(): String = "System(text=$text)"
    }

    /** User message. */
    @Serializable
    public class User(
        /** Text the user sent. */
        public val text: String,
        /** Extensible content parts beyond text; empty by default. */
        public val parts: List<ContentPart> = emptyList(),
    ) : Message {
        /** Returns a copy with [text] replaced. */
        public fun withText(text: String): User = User(text, parts)

        /** Returns a copy with [parts] replaced. */
        public fun withParts(parts: List<ContentPart>): User = User(text, parts)

        override fun equals(other: Any?): Boolean = other is User && text == other.text && parts == other.parts

        override fun hashCode(): Int = listOf(text, parts).hashCode()

        override fun toString(): String = "User(text=$text, parts=$parts)"
    }

    /** Assistant message, optionally carrying tool calls. */
    @Serializable
    public class Assistant(
        /** Reply text; empty when the model only called tools. */
        public val text: String,
        /** Tool calls the model made in this reply; empty by default. */
        public val toolCalls: List<ToolCall> = emptyList(),
        /** Extensible content parts beyond text; empty by default. */
        public val parts: List<ContentPart> = emptyList(),
    ) : Message {
        /** Returns a copy with [text] replaced. */
        public fun withText(text: String): Assistant = Assistant(text, toolCalls, parts)

        /** Returns a copy with [toolCalls] replaced. */
        public fun withToolCalls(toolCalls: List<ToolCall>): Assistant = Assistant(text, toolCalls, parts)

        /** Returns a copy with [parts] replaced. */
        public fun withParts(parts: List<ContentPart>): Assistant = Assistant(text, toolCalls, parts)

        override fun equals(other: Any?): Boolean =
            other is Assistant && text == other.text && toolCalls == other.toolCalls && parts == other.parts

        override fun hashCode(): Int = listOf(text, toolCalls, parts).hashCode()

        override fun toString(): String = "Assistant(text=$text, toolCalls=$toolCalls, parts=$parts)"
    }

    /** History entry for one tool call's output, as stored and sent back to the model; the [ToolResult] middleware sees also carries the outcome. The JSON type name stays the one written before the rename. */
    @Serializable
    @SerialName("dev.ryvn.kait.Message.ToolResult")
    public class ToolOutput private constructor(
        /** Id of the tool call this result answers. */
        public val toolCallId: String,
        /** Tool result text the model reads, or the error feedback when [isError]. */
        public val text: String,
        /** True when this result or event represents a failure. */
        public val isError: Boolean = false,
        /** Name of the tool the model called; the loop fills it, and null is omitted from JSON. */
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val toolName: String? = null,
        /**
         * Experimental: what the tool returned beside the text, from [ToolContent.parts]; empty by default and then omitted
         * from JSON. A version of Kait before this field cannot read a message that has parts.
         */
        @ExperimentalKaitApi
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val parts: List<ContentPart> = emptyList(),
    ) : Message {
        /** Output without parts; set them with [withParts]. */
        public constructor(toolCallId: String, text: String, isError: Boolean = false, toolName: String? = null) :
            this(toolCallId, text, isError, toolName, emptyList())

        /** Returns a copy answering [toolCallId]. */
        public fun withToolCallId(toolCallId: String): ToolOutput = ToolOutput(toolCallId, text, isError, toolName, parts)

        /** Returns a copy with [text] replaced. */
        public fun withText(text: String): ToolOutput = ToolOutput(toolCallId, text, isError, toolName, parts)

        /** Returns a copy with [isError] replaced. */
        public fun withIsError(isError: Boolean): ToolOutput = ToolOutput(toolCallId, text, isError, toolName, parts)

        /** Returns a copy with [toolName] replaced. */
        public fun withToolName(toolName: String?): ToolOutput = ToolOutput(toolCallId, text, isError, toolName, parts)

        /** Experimental: returns a copy with [parts] replaced. */
        @ExperimentalKaitApi
        public fun withParts(parts: List<ContentPart>): ToolOutput = ToolOutput(toolCallId, text, isError, toolName, parts)

        override fun equals(other: Any?): Boolean =
            other is ToolOutput &&
                toolCallId == other.toolCallId &&
                text == other.text &&
                isError == other.isError &&
                toolName == other.toolName &&
                parts == other.parts

        override fun hashCode(): Int = listOf(toolCallId, text, isError, toolName, parts).hashCode()

        override fun toString(): String =
            "ToolOutput(toolCallId=$toolCallId, text=$text, isError=$isError, toolName=$toolName" +
                (if (parts.isEmpty()) ")" else ", parts=$parts)")
    }
}

/** One model-requested tool invocation. A plain class: changed copies come from the `with` functions. */
@Serializable
public class ToolCall(
    /** Provider-assigned id of this call; the matching [Message.ToolOutput.toolCallId] answers it. */
    public val id: String,
    /** Name of the tool the model asked to call. */
    public val name: String,
    /** Tool call arguments as a JSON object. */
    @Serializable(with = ToolArgumentsSerializer::class)
    public val arguments: JsonObject,
    /** Why argument parsing failed, or null when arguments parsed cleanly. */
    public val argumentsError: String? = null,
) {
    /** Returns a copy with [id] replaced. */
    public fun withId(id: String): ToolCall = ToolCall(id, name, arguments, argumentsError)

    /** Returns a copy with [name] replaced. */
    public fun withName(name: String): ToolCall = ToolCall(id, name, arguments, argumentsError)

    /** Returns a copy with [arguments] replaced. */
    public fun withArguments(arguments: JsonObject): ToolCall = ToolCall(id, name, arguments, argumentsError)

    /**
     * Experimental, for model adapters: a copy with the arguments parsed from [json], the text a provider sent. Text
     * that is blank, no JSON object, over 1048576 characters or nested deeper than 64 levels (KAIT-E142) leaves them
     * empty and sets [argumentsError], so the tool does not run and the model reads why.
     */
    @ExperimentalKaitApi
    public fun withArgumentsJson(json: String): ToolCall = parsedArguments(this, json)

    /**
     * Experimental, for agent runtimes: this call when its [arguments] hold at most 1048576 characters and 64 levels of
     * nesting, else a copy with none and [argumentsError] set (KAIT-E142). Kait asks this of every call any model makes.
     */
    @ExperimentalKaitApi
    public fun withinArgumentLimits(): ToolCall =
        argumentsOverLimit(arguments)?.let { ToolCall(id, name, JsonObject(emptyMap()), "the model sent $it") } ?: this

    /** Returns a copy with [argumentsError] replaced. */
    public fun withArgumentsError(argumentsError: String?): ToolCall = ToolCall(id, name, arguments, argumentsError)

    override fun equals(other: Any?): Boolean =
        other is ToolCall &&
            id == other.id &&
            name == other.name &&
            arguments == other.arguments &&
            argumentsError == other.argumentsError

    override fun hashCode(): Int = listOf(id, name, arguments, argumentsError).hashCode()

    override fun toString(): String = "ToolCall(id=$id, name=$name, arguments=$arguments, argumentsError=$argumentsError)"
}

/**
 * Token counts for one or more model calls; both default to 0. Sums saturate at [Int.MAX_VALUE] instead of wrapping:
 * a count of [Int.MAX_VALUE] means at least that many. A plain class: changed copies come from the `with` functions.
 */
@Serializable
public class Usage(
    /** Prompt tokens consumed; default 0. */
    public val inputTokens: Int = 0,
    /** Completion tokens produced; default 0. */
    public val outputTokens: Int = 0,
) {
    /** Input plus output tokens, saturating at [Int.MAX_VALUE]. */
    public val totalTokens: Int get() = saturatedSum(inputTokens, outputTokens)

    /** Returns the sum of two usages; each count saturates at [Int.MAX_VALUE] instead of wrapping. */
    public operator fun plus(other: Usage): Usage =
        Usage(saturatedSum(inputTokens, other.inputTokens), saturatedSum(outputTokens, other.outputTokens))

    /** Returns a copy with [inputTokens] replaced. */
    public fun withInputTokens(inputTokens: Int): Usage = Usage(inputTokens, outputTokens)

    /** Returns a copy with [outputTokens] replaced. */
    public fun withOutputTokens(outputTokens: Int): Usage = Usage(inputTokens, outputTokens)

    override fun equals(other: Any?): Boolean =
        other is Usage && inputTokens == other.inputTokens && outputTokens == other.outputTokens

    override fun hashCode(): Int = 31 * inputTokens + outputTokens

    override fun toString(): String = "Usage(inputTokens=$inputTokens, outputTokens=$outputTokens)"
}

private fun saturatedSum(a: Int, b: Int): Int =
    (a.toLong() + b).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

/** Why a model response or run finished. */
public enum class FinishReason {
    /** Model finished normally. */
    Stop,
    /** Model requested tool calls. */
    ToolCalls,
    /** Output was truncated at the length limit. */
    Length,
    /** Provider content filter stopped generation. */
    ContentFilter,
    /** Provider gave no recognised finish reason. */
    Unknown,
}

/** Immutable run state passed through middleware hooks; a hook returns a changed state built with the `with` functions. */
public class AgentState(
    /** Messages of the run so far, oldest first. */
    public val messages: List<Message>,
    /** Current model round, starting at 0. */
    public val step: Int = 0,
    /** Tokens the run has used so far. */
    public val usage: Usage = Usage(),
) {
    /** Returns a copy with [messages] replaced. */
    public fun withMessages(messages: List<Message>): AgentState = AgentState(messages, step, usage)

    /** Returns a copy with [step] replaced. */
    public fun withStep(step: Int): AgentState = AgentState(messages, step, usage)

    /** Returns a copy with [usage] replaced. */
    public fun withUsage(usage: Usage): AgentState = AgentState(messages, step, usage)

    override fun equals(other: Any?): Boolean =
        other is AgentState && messages == other.messages && step == other.step && usage == other.usage

    override fun hashCode(): Int = listOf(messages, step, usage).hashCode()

    override fun toString(): String = "AgentState(messages=$messages, step=$step, usage=$usage)"
}

/** Final result of a completed run. */
public class AgentResult private constructor(
    /** Final answer text. */
    public val text: String,
    /** Messages of the run, oldest first. */
    public val messages: List<Message>,
    /** Tokens the run used, summed over its model calls. */
    public val usage: Usage,
    /** Why the run's last model response finished; check for [FinishReason.Length] truncation. */
    public val finishReason: FinishReason,
    /** Id of the run that produced this result; empty when not assigned. */
    public val runId: String,
    /**
     * Provider attempts spent by the whole run, retries and `KaitRun.callModel` calls included; 0 when not assigned.
     * A listener's `ModelCallRecord.attempts` counts the attempts of one model call.
     */
    public val providerAttempts: Int,
    /**
     * Experimental: the tool calls of this run that are over, in the order the model made them, with how each ended. A
     * resumed turn's list begins with the calls it made before it stopped. A call that was never started, as each of a
     * reply that a middleware rejected, is not in it, and neither are the calls of a child run, which has its own
     * ([RunToolCall.childRunId]). When [allToolCallsRecorded] is false the list may lack calls.
     */
    @property:ExperimentalKaitApi
    public val toolCalls: List<RunToolCall>,
    /**
     * Experimental: whether [toolCalls] holds every call of this run that is over. False for a turn that began under a
     * version of Kait that did not record how its calls ended, and for a result whose runtime never said so.
     */
    @property:ExperimentalKaitApi
    public val allToolCallsRecorded: Boolean,
) {
    /**
     * Result with no run id, 0 provider attempts and no recorded tool calls; runtimes set them with [withRunId],
     * [withProviderAttempts], [withToolCalls] and [withAllToolCallsRecorded].
     */
    public constructor(
        text: String,
        messages: List<Message>,
        usage: Usage,
        finishReason: FinishReason,
    ) : this(
        text, messages, usage, finishReason, runId = "", providerAttempts = 0, toolCalls = emptyList(), allToolCallsRecorded = false,
    )

    /**
     * Experimental: whether this run made at least one write and every write the model asked for went through. It is true
     * only when every call is recorded ([allToolCallsRecorded]) and, for each tool and idempotency key, the last call
     * completed in the tool's handler. So a write that failed and then completed under the same key went through.
     *
     * False means "not established", never "nothing was written": there was no write, or one was refused, failed, was
     * answered by a middleware or has an unknown outcome, or older calls are not recorded. [toolCalls] says which. A call
     * handed to a child agent makes it false too, even when every write of the child completed: read the child's own run
     * ([RunToolCall.childRunId]).
     *
     * It speaks of the calls the model made, not of a write inside a handler, a durable step or a run scope. A write
     * completed when its handler returned: that is all it says for a run without an execution store. An adapter that
     * returns an error as text ends its write as completed too; the row `external-answers` of `notEstablished` in the
     * agent's [manifest] says so.
     */
    @ExperimentalKaitApi
    public val allWritesCompleted: Boolean get() = allToolCallsRecorded && toolCalls.everyWriteCompleted()

    /**
     * Experimental: the files the tools of this run handed over with `toolFile`, from the `parts` of [toolCalls] in their
     * order, each id once. A part says that a file was made, not that it is still kept: `Agent.openFile` with [runId]
     * and the part's id gives the bytes, or null. When [allToolCallsRecorded] is false the list may lack files.
     */
    @ExperimentalKaitApi
    public val files: List<FileContentPart>
        get() = toolCalls.flatMap { it.content?.parts.orEmpty() }.filterIsInstance<FileContentPart>().distinctBy { it.id }

    private fun with(
        text: String = this.text,
        messages: List<Message> = this.messages,
        usage: Usage = this.usage,
        finishReason: FinishReason = this.finishReason,
        runId: String = this.runId,
        providerAttempts: Int = this.providerAttempts,
        toolCalls: List<RunToolCall> = this.toolCalls,
        allToolCallsRecorded: Boolean = this.allToolCallsRecorded,
    ): AgentResult = AgentResult(text, messages, usage, finishReason, runId, providerAttempts, toolCalls, allToolCallsRecorded)

    /** Returns a copy with [text] replaced. */
    public fun withText(text: String): AgentResult = with(text = text)

    /** Returns a copy with [messages] replaced. */
    public fun withMessages(messages: List<Message>): AgentResult = with(messages = messages)

    /** Returns a copy with [usage] replaced. */
    public fun withUsage(usage: Usage): AgentResult = with(usage = usage)

    /** Returns a copy with [finishReason] replaced. */
    public fun withFinishReason(finishReason: FinishReason): AgentResult = with(finishReason = finishReason)

    /** Returns a copy with [runId] replaced. */
    public fun withRunId(runId: String): AgentResult = with(runId = runId)

    /** Returns a copy with [providerAttempts] replaced. */
    public fun withProviderAttempts(providerAttempts: Int): AgentResult = with(providerAttempts = providerAttempts)

    /** Experimental, for a runtime and tests: returns a copy with [toolCalls] replaced. */
    @ExperimentalKaitApi
    public fun withToolCalls(toolCalls: List<RunToolCall>): AgentResult = with(toolCalls = toolCalls)

    /** Experimental, for a runtime and tests: returns a copy with [allToolCallsRecorded] replaced. */
    @ExperimentalKaitApi
    public fun withAllToolCallsRecorded(allToolCallsRecorded: Boolean): AgentResult = with(allToolCallsRecorded = allToolCallsRecorded)

    override fun equals(other: Any?): Boolean =
        other is AgentResult &&
            text == other.text &&
            messages == other.messages &&
            usage == other.usage &&
            finishReason == other.finishReason &&
            runId == other.runId &&
            providerAttempts == other.providerAttempts &&
            toolCalls == other.toolCalls &&
            allToolCallsRecorded == other.allToolCallsRecorded

    override fun hashCode(): Int =
        listOf(text, messages, usage, finishReason, runId, providerAttempts, toolCalls, allToolCallsRecorded).hashCode()

    override fun toString(): String =
        "AgentResult(text=$text, messages=$messages, usage=$usage, finishReason=$finishReason, " +
            "runId=$runId, providerAttempts=$providerAttempts, toolCalls=$toolCalls, allToolCallsRecorded=$allToolCallsRecorded)"
}

/** [value] is the validated model output; an `afterAgent` rewrite changes result text only, not saved history or [value]. */
public class StructuredResult<T> private constructor(
    /** The parsed structured value. */
    public val value: T,
    /** Tokens the run used, summed over its model calls. */
    public val usage: Usage,
    /** Id of the run that produced this result; empty when not assigned. */
    public val runId: String,
) {
    /** Result with no run id; runtimes set it with [withRunId]. */
    public constructor(value: T, usage: Usage) : this(value, usage, runId = "")

    /** Returns a copy with [value] replaced. */
    public fun withValue(value: T): StructuredResult<T> = StructuredResult(value, usage, runId)

    /** Returns a copy with [usage] replaced. */
    public fun withUsage(usage: Usage): StructuredResult<T> = StructuredResult(value, usage, runId)

    /** Returns a copy with [runId] replaced. */
    public fun withRunId(runId: String): StructuredResult<T> = StructuredResult(value, usage, runId)

    override fun equals(other: Any?): Boolean =
        other is StructuredResult<*> && value == other.value && usage == other.usage && runId == other.runId

    override fun hashCode(): Int = listOf(value, usage, runId).hashCode()

    override fun toString(): String = "StructuredResult(value=$value, usage=$usage, runId=$runId)"
}

/** How a tool call ended: completed, failed, rejected, cancelled, or unknown. */
public enum class ToolCallOutcome {
    /** Tool executed and returned a result. */
    Completed,
    /** Tool execution failed. */
    Failed,
    /**
     * Tool call was denied at the gate or refused by a tool call limit, and never executed; or its handler started
     * and refused it by throwing [ToolDeniedException]. One exception: a read whose handler was still running when a
     * middleware around it refused the call has this outcome too, though the handler was called; a write in that place is
     * [Unknown].
     */
    Rejected,
    /** Tool call was cancelled before completing. */
    Cancelled,
    /** A write may have taken effect; reconcile its intent identity before any retry. */
    Unknown,
}

/**
 * What `agent.stream` emits while a run goes: text tokens, tool calls starting and finishing, experimental [Custom]
 * events, and the completion. Each kind is a plain class:
 * changed copies come from the `with` functions. The envelope fields [runId], [eventId], [sequence] and
 * [schemaVersion] are not constructor properties, so `equals`, `hashCode` and `toString` ignore them: two events with
 * the same content are equal whichever run emitted them, and an event built by a constructor or a `with` function has
 * the envelope fields unset, ready to be stamped.
 */
public sealed interface AgentEvent {
    /** Experimental, like the envelope codec that writes it: id of the run that emitted this event; empty when not assigned. */
    @ExperimentalKaitApi
    public val runId: String
    /** Experimental, like the envelope codec that writes it: id of this event within its run; empty when not assigned. */
    @ExperimentalKaitApi
    public val eventId: String
    /** Experimental, like the envelope codec that writes it: position of this event in its run, starting at 0. */
    @ExperimentalKaitApi
    public val sequence: Long
    /** Experimental, like the envelope codec that writes it: event payload schema version; current version is 2. */
    @ExperimentalKaitApi
    public val schemaVersion: Int

    /** Streamed text delta. */
    public class Token(
        /** Text added since the previous token; join the deltas in order for the full reply. */
        public val text: String,
    ) : AgentEvent {
        @ExperimentalKaitApi
        override var runId: String = ""
            internal set
        @ExperimentalKaitApi
        override var eventId: String = ""
            internal set
        @ExperimentalKaitApi
        override var sequence: Long = 0
            internal set
        @ExperimentalKaitApi
        override var schemaVersion: Int = 2
            internal set

        override fun equals(other: Any?): Boolean = other is Token && text == other.text

        override fun hashCode(): Int = text.hashCode()

        override fun toString(): String = "Token(text=$text)"
    }

    /** A tool call started executing. */
    public class ToolStarted(
        /** Id of the tool call, the [ToolCall.id] its [ToolFinished] repeats. */
        public val id: String,
        /** Name of the tool being called. */
        public val name: String,
        /** Tool call arguments as a JSON object. */
        public val arguments: JsonObject,
    ) : AgentEvent {
        @ExperimentalKaitApi
        override var runId: String = ""
            internal set
        @ExperimentalKaitApi
        override var eventId: String = ""
            internal set
        @ExperimentalKaitApi
        override var sequence: Long = 0
            internal set
        @ExperimentalKaitApi
        override var schemaVersion: Int = 2
            internal set

        /** Returns an unstamped copy with [id] replaced. */
        public fun withId(id: String): ToolStarted = ToolStarted(id, name, arguments)

        /** Returns an unstamped copy with [name] replaced. */
        public fun withName(name: String): ToolStarted = ToolStarted(id, name, arguments)

        /** Returns an unstamped copy with [arguments] replaced. */
        public fun withArguments(arguments: JsonObject): ToolStarted = ToolStarted(id, name, arguments)

        override fun equals(other: Any?): Boolean =
            other is ToolStarted && id == other.id && name == other.name && arguments == other.arguments

        override fun hashCode(): Int = listOf(id, name, arguments).hashCode()

        override fun toString(): String = "ToolStarted(id=$id, name=$name, arguments=$arguments)"
    }

    /** A tool call reached its single terminal outcome; a collector that cancelled the stream first never sees it. */
    public class ToolFinished(
        /** Id of the tool call, the [ToolCall.id] its [ToolStarted] carried. */
        public val id: String,
        /** Name of the tool that was called. */
        public val name: String,
        /** Tool result text sent back to the model, or the error feedback when [isError]. */
        public val result: String,
        /** True when this result or event represents a failure. */
        public val isError: Boolean,
        /** Terminal outcome of the tool call. */
        public val outcome: ToolCallOutcome =
            if (isError) ToolCallOutcome.Failed else ToolCallOutcome.Completed,
    ) : AgentEvent {
        @ExperimentalKaitApi
        override var runId: String = ""
            internal set
        @ExperimentalKaitApi
        override var eventId: String = ""
            internal set
        @ExperimentalKaitApi
        override var sequence: Long = 0
            internal set
        @ExperimentalKaitApi
        override var schemaVersion: Int = 2
            internal set

        /** Returns an unstamped copy with [id] replaced. */
        public fun withId(id: String): ToolFinished = ToolFinished(id, name, result, isError, outcome)

        /** Returns an unstamped copy with [name] replaced. */
        public fun withName(name: String): ToolFinished = ToolFinished(id, name, result, isError, outcome)

        /** Returns an unstamped copy with [result] replaced. */
        public fun withResult(result: String): ToolFinished = ToolFinished(id, name, result, isError, outcome)

        /**
         * Returns an unstamped copy with [isError] replaced. An [outcome] derived from the old [isError] (`Completed` or
         * `Failed`) is derived again from the new one; any other outcome, such as `Unknown` or `Rejected`, is kept.
         */
        public fun withIsError(isError: Boolean): ToolFinished =
            ToolFinished(
                id, name, result, isError,
                if (outcome == derivedOutcome(this.isError)) derivedOutcome(isError) else outcome,
            )

        /** Returns an unstamped copy with [outcome] replaced. */
        public fun withOutcome(outcome: ToolCallOutcome): ToolFinished = ToolFinished(id, name, result, isError, outcome)

        override fun equals(other: Any?): Boolean =
            other is ToolFinished &&
                id == other.id &&
                name == other.name &&
                result == other.result &&
                isError == other.isError &&
                outcome == other.outcome

        override fun hashCode(): Int = listOf(id, name, result, isError, outcome).hashCode()

        override fun toString(): String =
            "ToolFinished(id=$id, name=$name, result=$result, isError=$isError, outcome=$outcome)"
    }

    /** Third-party event kind carried as a type/payload envelope. */
    @ExperimentalKaitApi
    public class Custom(
        /** Stable wire name of this event kind. */
        public val type: String,
        /** JSON payload of this event. */
        public val payload: JsonObject,
    ) : AgentEvent {
        @ExperimentalKaitApi
        override var runId: String = ""
            internal set
        @ExperimentalKaitApi
        override var eventId: String = ""
            internal set
        @ExperimentalKaitApi
        override var sequence: Long = 0
            internal set
        @ExperimentalKaitApi
        override var schemaVersion: Int = 2
            internal set

        /** Returns an unstamped copy with [type] replaced. */
        public fun withType(type: String): Custom = Custom(type, payload)

        /** Returns an unstamped copy with [payload] replaced. */
        public fun withPayload(payload: JsonObject): Custom = Custom(type, payload)

        override fun equals(other: Any?): Boolean = other is Custom && type == other.type && payload == other.payload

        override fun hashCode(): Int = listOf(type, payload).hashCode()

        override fun toString(): String = "Custom(type=$type, payload=$payload)"
    }

    /** Run completed successfully, or the successful run end. */
    public class Completed(
        /** Final answer text, the same as [AgentResult.text]. */
        public val text: String,
        /** Tokens the run used, the same as [AgentResult.usage]. */
        public val usage: Usage,
        /** Why the run's last model response finished; check for [FinishReason.Length] truncation. */
        public val finishReason: FinishReason,
    ) : AgentEvent {
        @ExperimentalKaitApi
        override var runId: String = ""
            internal set
        @ExperimentalKaitApi
        override var eventId: String = ""
            internal set
        @ExperimentalKaitApi
        override var sequence: Long = 0
            internal set
        @ExperimentalKaitApi
        override var schemaVersion: Int = 2
            internal set

        /** Returns an unstamped copy with [text] replaced. */
        public fun withText(text: String): Completed = Completed(text, usage, finishReason)

        /** Returns an unstamped copy with [usage] replaced. */
        public fun withUsage(usage: Usage): Completed = Completed(text, usage, finishReason)

        /** Returns an unstamped copy with [finishReason] replaced. */
        public fun withFinishReason(finishReason: FinishReason): Completed = Completed(text, usage, finishReason)

        override fun equals(other: Any?): Boolean =
            other is Completed && text == other.text && usage == other.usage && finishReason == other.finishReason

        override fun hashCode(): Int = listOf(text, usage, finishReason).hashCode()

        override fun toString(): String = "Completed(text=$text, usage=$usage, finishReason=$finishReason)"
    }
}

/** Returns a copy of this event carrying [runId] and [sequence]; the event itself is never changed. */
internal fun AgentEvent.stamped(runId: String, sequence: Long): AgentEvent =
    withEnvelope(runId, if (runId.isEmpty()) "" else "$runId:$sequence", sequence, schemaVersion)

/** Returns a copy of this event with the given envelope fields; the event itself is never changed. */
internal fun AgentEvent.withEnvelope(
    runId: String,
    eventId: String,
    sequence: Long,
    schemaVersion: Int,
): AgentEvent = when (this) {
    is AgentEvent.Token -> AgentEvent.Token(text).also {
        it.runId = runId; it.eventId = eventId; it.sequence = sequence; it.schemaVersion = schemaVersion
    }
    is AgentEvent.ToolStarted -> AgentEvent.ToolStarted(id, name, arguments).also {
        it.runId = runId; it.eventId = eventId; it.sequence = sequence; it.schemaVersion = schemaVersion
    }
    is AgentEvent.ToolFinished -> AgentEvent.ToolFinished(id, name, result, isError, outcome).also {
        it.runId = runId; it.eventId = eventId; it.sequence = sequence; it.schemaVersion = schemaVersion
    }
    is AgentEvent.Custom -> AgentEvent.Custom(type, payload).also {
        it.runId = runId; it.eventId = eventId; it.sequence = sequence; it.schemaVersion = schemaVersion
    }
    is AgentEvent.Completed -> AgentEvent.Completed(text, usage, finishReason).also {
        it.runId = runId; it.eventId = eventId; it.sequence = sequence; it.schemaVersion = schemaVersion
    }
}
