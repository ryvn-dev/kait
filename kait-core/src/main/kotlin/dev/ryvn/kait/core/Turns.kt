@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * What a turn keeps in its run's state between calls of start and resume, as format 1 of the run snapshot's opaque
 * JSON: [Started] before the first model step that calls a tool, [Tools] from the moment a step's tool calls are known
 * until the next one, with the step's history, calls and the results of the calls that already have one.
 */
internal sealed interface TurnCheckpoint {
    val rejections: Map<String, Rejection>

    class Started(
        val message: String,
        val conversationId: String?,
        override val rejections: Map<String, Rejection> = emptyMap(),
    ) : TurnCheckpoint

    class Tools(
        val conversationId: String?,
        val conversationVersion: Long?,
        val messages: List<Message>,
        val discarded: List<Int>,
        val historySize: Int,
        val step: Int,
        val reasksUsed: Int,
        val inputTokens: Long,
        val outputTokens: Long,
        val completedToolCalls: List<String>,
        val calls: List<ToolCall>,
        val visibleTools: Set<String>?,
        val results: Map<Int, ToolResult>,
        override val rejections: Map<String, Rejection> = emptyMap(),
        /** For each call, [declarationOf] its tool when the step's calls became known; a resume needs the same. */
        val declarations: List<String?> = emptyList(),
        /** The binding of each call that needs a person, by call index, as settled when the step paused. */
        val bindings: Map<Int, ApprovalBinding> = emptyMap(),
    ) : TurnCheckpoint

    /** A rejection's [message] as [by] gave it; the model reads it only when the approval was denied by [by]. */
    class Rejection(val by: String, val message: String)

    companion object {
        private const val FORMAT = 1
        private val messageList = ListSerializer(Message.serializer())
        private val toolCallList = ListSerializer(ToolCall.serializer())

        fun encode(checkpoint: TurnCheckpoint): JsonObject = buildJsonObject {
            put("kaitTurn", FORMAT)
            put(
                "rejections",
                buildJsonObject {
                    for ((id, rejection) in checkpoint.rejections) {
                        put(id, buildJsonObject { put("by", rejection.by); put("message", rejection.message) })
                    }
                },
            )
            when (checkpoint) {
                is Started -> {
                    put("phase", "started")
                    put("message", checkpoint.message)
                    put("conversationId", checkpoint.conversationId)
                }
                is Tools -> {
                    put("phase", "tools")
                    put("conversationId", checkpoint.conversationId)
                    put("conversationVersion", checkpoint.conversationVersion)
                    put("messages", Json.encodeToJsonElement(messageList, checkpoint.messages))
                    put("discarded", buildJsonArray { checkpoint.discarded.forEach { add(JsonPrimitive(it)) } })
                    put("historySize", checkpoint.historySize)
                    put("step", checkpoint.step)
                    put("reasksUsed", checkpoint.reasksUsed)
                    put("inputTokens", checkpoint.inputTokens)
                    put("outputTokens", checkpoint.outputTokens)
                    put("completedToolCalls", buildJsonArray { checkpoint.completedToolCalls.forEach { add(JsonPrimitive(it)) } })
                    put("calls", Json.encodeToJsonElement(toolCallList, checkpoint.calls))
                    put(
                        "visibleTools",
                        checkpoint.visibleTools?.let { names -> buildJsonArray { names.sorted().forEach { add(JsonPrimitive(it)) } } }
                            ?: JsonNull,
                    )
                    put(
                        "results",
                        buildJsonObject {
                            for ((index, result) in checkpoint.results.toSortedMap()) {
                                put(
                                    index.toString(),
                                    buildJsonObject {
                                        put("text", result.text)
                                        put("isError", result.isError)
                                        put("outcome", result.outcome.name)
                                    },
                                )
                            }
                        },
                    )
                    put(
                        "declarations",
                        buildJsonArray { checkpoint.declarations.forEach { add(it?.let(::JsonPrimitive) ?: JsonNull) } },
                    )
                    put(
                        "bindings",
                        buildJsonObject {
                            for ((index, binding) in checkpoint.bindings.toSortedMap()) put(index.toString(), encodeBinding(binding))
                        },
                    )
                }
            }
        }

        /** The checkpoint in [state]; an IllegalArgumentException naming [runId] for state no turn wrote. */
        fun decode(runId: String, state: JsonElement): TurnCheckpoint {
            val fields = state as? JsonObject
            require(fields != null && (fields["kaitTurn"] as? JsonPrimitive)?.intOrNull == FORMAT) {
                "Run '$runId' was not started with agent.start, so it cannot be resumed as a turn: its state is not a " +
                    "turn's. Resume a run id that start returned, or use runScope for runs written by your own code."
            }
            fun text(key: String): String? = (fields[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun int(key: String): Int = (fields[key] as? JsonPrimitive)?.intOrNull ?: 0
            fun long(key: String): Long = (fields[key] as? JsonPrimitive)?.longOrNull ?: 0L
            val rejections = (fields["rejections"] as? JsonObject).orEmpty().mapValues { (_, value) ->
                val entry = value.jsonObject
                Rejection(
                    (entry["by"] as JsonPrimitive).content,
                    (entry["message"] as JsonPrimitive).content,
                )
            }
            return when (text("phase")) {
                "started" -> Started(text("message") ?: "", text("conversationId"), rejections)
                "tools" -> Tools(
                    conversationId = text("conversationId"),
                    conversationVersion = (fields["conversationVersion"] as? JsonPrimitive)?.longOrNull,
                    messages = Json.decodeFromJsonElement(messageList, fields.getValue("messages")),
                    discarded = fields["discarded"]?.jsonArray.orEmpty().map { (it as JsonPrimitive).intOrNull ?: -1 },
                    historySize = int("historySize"),
                    step = int("step"),
                    reasksUsed = int("reasksUsed"),
                    inputTokens = long("inputTokens"),
                    outputTokens = long("outputTokens"),
                    completedToolCalls = fields["completedToolCalls"]?.jsonArray.orEmpty().map { (it as JsonPrimitive).content },
                    calls = Json.decodeFromJsonElement(toolCallList, fields.getValue("calls")),
                    visibleTools = (fields["visibleTools"] as? JsonArray)?.map { (it as JsonPrimitive).content }?.toSet(),
                    results = (fields["results"] as? JsonObject).orEmpty().entries.associate { (index, value) ->
                        val result = value.jsonObject
                        val isError = (result["isError"] as? JsonPrimitive)?.booleanOrNull ?: true
                        val outcome = (result["outcome"] as? JsonPrimitive)?.contentOrNull
                            ?.let { name -> ToolCallOutcome.entries.firstOrNull { it.name == name } }
                        index.toInt() to ToolResult("", (result["text"] as? JsonPrimitive)?.contentOrNull ?: "", isError)
                            .let { if (outcome != null) it.withOutcome(outcome) else it }
                    },
                    rejections = rejections,
                    declarations = fields["declarations"]?.jsonArray.orEmpty().map { (it as? JsonPrimitive)?.contentOrNull },
                    bindings = (fields["bindings"] as? JsonObject).orEmpty().entries.associate { (index, value) ->
                        index.toInt() to decodeBinding(value.jsonObject)
                    },
                )
                else -> throw IllegalArgumentException(
                    "Run '$runId' has turn state of an unknown phase '${text("phase")}', so it was not resumed.",
                )
            }
        }

        private fun encodeBinding(binding: ApprovalBinding): JsonObject = buildJsonObject {
            put("runId", binding.runId)
            put("stepId", binding.step.id)
            put("stepVersion", binding.step.version)
            put("toolName", binding.toolName)
            put("argumentsHash", binding.argumentsHash)
            put("principal", binding.principal)
            put("tenant", binding.tenant)
            put("domainVersion", binding.domainVersion)
        }

        private fun decodeBinding(fields: JsonObject): ApprovalBinding {
            fun text(key: String): String = (fields.getValue(key) as JsonPrimitive).also { require(it.isString) }.content
            return ApprovalBinding(
                text("runId"), StepKey(text("stepId"), (fields.getValue("stepVersion") as JsonPrimitive).int),
                text("toolName"), text("argumentsHash"), text("principal"), text("tenant"), text("domainVersion"),
            )
        }

        fun withRejection(checkpoint: TurnCheckpoint, approvalId: String, rejection: Rejection): TurnCheckpoint {
            val rejections = checkpoint.rejections + (approvalId to rejection)
            return when (checkpoint) {
                is Started -> Started(checkpoint.message, checkpoint.conversationId, rejections)
                is Tools -> Tools(
                    checkpoint.conversationId, checkpoint.conversationVersion, checkpoint.messages, checkpoint.discarded,
                    checkpoint.historySize, checkpoint.step, checkpoint.reasksUsed, checkpoint.inputTokens,
                    checkpoint.outputTokens, checkpoint.completedToolCalls, checkpoint.calls, checkpoint.visibleTools,
                    checkpoint.results, rejections, checkpoint.declarations, checkpoint.bindings,
                )
            }
        }
    }
}

/**
 * One call of start or resume: the run it writes under [durable], the checkpoint it continues from, if any, and the
 * approvals it paused for, once it did.
 */
internal class TurnSession(
    val durable: DurableRunState,
    val restored: TurnCheckpoint?,
) {
    @Volatile
    var paused: List<PendingApproval>? = null

    val rejections: Map<String, TurnCheckpoint.Rejection> get() = restored?.rejections.orEmpty()

    /** Saves [checkpoint] as the run's state with [status], at the version this call holds. */
    suspend fun save(checkpoint: TurnCheckpoint, status: RunStatus) {
        durable.mutex.withLock {
            durable.loadOrCreate()
            durable.version = durable.store.saveRun(durable.runId, status, TurnCheckpoint.encode(checkpoint), durable.version)
        }
    }

    /** Marks the run finished: its answer was returned and its history saved; it cannot be resumed again. */
    suspend fun finish() {
        durable.mutex.withLock {
            durable.loadOrCreate()
            durable.version = durable.store.saveRun(
                durable.runId, RunStatus.Finished, buildJsonObject { put("kaitTurn", 1); put("phase", "finished") }, durable.version,
            )
        }
    }
}

/** The step id of tool call [index] of model step [step] of a turn: where its approval and its write are recorded. */
internal fun turnStepId(step: Int, index: Int): String = "tool-call:$step:$index"

/**
 * What a paused call's tool was declared as, for comparing with the agent that resumes it: its name, schema, whether it
 * writes and whether it needs a person; null for a tool the agent does not have.
 */
internal fun declarationOf(tool: Tool?): String? = tool?.let {
    canonicalArgumentsHash(
        buildJsonObject {
            put("name", it.name)
            put("parameters", it.parameters)
            put("writes", it.writes)
            put("needsPerson", it.approval != null)
        },
    )
}

/** KAIT-E221: the agent resuming run [runId] is not set up as the one that paused it, as [what] says; nothing ran. */
internal fun changedSetup(runId: String, what: String): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E221",
    "Run '$runId' paused under another agent setup: $what. Nothing was recorded and no tool ran. Resume it with an " +
        "agent built as the one that started it (the same tools, each declared as before, and the same kind of " +
        "checkpointer), or leave the run and start the work again under a new run id.",
)
