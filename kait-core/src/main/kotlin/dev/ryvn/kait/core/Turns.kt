@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.CheckpointVersioning
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * What a turn keeps in its run's state between calls of start and resume, as format 5 of the run snapshot's opaque
 * JSON: [Started] until its first model request, [Model] from each provider attempt on, [Tools] from the moment a
 * step's tool calls are known until the next request, with the step's calls and the results of the calls that already
 * have one, and [Committing] once its answer was accepted and its conversation is being saved. Earlier formats are read
 * as they were written: format 4 without message ids, format 3 also without the calls that needed no person, format 2
 * also without a lease, a child or a link, and only as [Started] and [Tools].
 */
internal sealed interface TurnCheckpoint {
    class Started(
        val message: String,
        val conversationId: String?,
    ) : TurnCheckpoint

    /** A checkpoint past the turn's start, which keeps its [progress]. */
    sealed interface Progressed : TurnCheckpoint {
        val progress: TurnProgress
    }

    /**
     * Saved before each provider attempt, the attempt counted: the request is [prefix], its system messages as they were
     * prepared, then the progress's messages, so a resume sends the same request without another beforeAgent or
     * beforeModel hook.
     */
    class Model(override val progress: TurnProgress, val prefix: List<Message>) : Progressed

    /**
     * The turn's answer, [text], was accepted and its conversation is being saved; with [cleanup], the conversation was
     * saved and the afterAgent hooks were about to run. A resume that read the turn back from its conversation goes on
     * from [saved], which is not stored.
     */
    class Committing(
        override val progress: TurnProgress,
        val text: String,
        val finishReason: FinishReason,
        val cleanup: Boolean,
        val saved: Boolean = false,
    ) : Progressed {
        fun asSaved(): Committing = Committing(progress, text, finishReason, cleanup, saved = true)

        /** The answer as the turn [runId] would have returned it before its afterAgent hooks. */
        fun result(runId: String): AgentResult =
            AgentResult(text, progress.messages, TokenTotals(progress.inputTokens, progress.outputTokens).usage, finishReason)
                .withRunId(runId)
                .withProviderAttempts(progress.providerAttempts)
    }

    class Tools(
        override val progress: TurnProgress,
        val calls: List<ToolCall>,
        val visibleTools: Set<String>?,
        val results: Map<Int, ToolResult>,
        /** For each call, [declarationOf] its tool when the step's calls became known; a resume needs the same. */
        val declarations: List<String?> = emptyList(),
        /** The binding of each call that needs a person, by call index, as settled when the step paused. */
        val bindings: Map<Int, ApprovalBinding> = emptyMap(),
        /** The child run the step's only call delegates to, once the call reached it; null for any other step. */
        val link: ParentLink? = null,
        /**
         * The calls that run without a person because their tool's `onlyWhen` said so when the step's calls became known.
         * Only a rule that counts the turn's earlier calls is asked again for them, and it can only take one out. Any
         * other call of a tool with an approval needs a person.
         */
        val unasked: Set<Int> = emptySet(),
    ) : Progressed {
        fun withLink(link: ParentLink?): Tools = Tools(progress, calls, visibleTools, results, declarations, bindings, link, unasked)

        fun withProgress(progress: TurnProgress): Tools =
            Tools(progress, calls, visibleTools, results, declarations, bindings, link, unasked)

        fun withUnasked(unasked: Set<Int>): Tools =
            Tools(progress, calls, visibleTools, results, declarations, bindings, link, unasked)
    }

    /**
     * A rejection's [message] as [by] gave it to resume; the model reads it only when the approval was denied by [by].
     * It is never kept in the run's state: the denial recorded for the call carries it.
     */
    class Rejection(val by: String, val message: String)

    companion object {
        private const val FORMAT = 5
        private const val LEGACY_FORMAT = 2

        /** The first format that names the calls which needed no person. */
        private const val UNASKED_FORMAT = 4

        /** The first format that names each message by an id. */
        private const val MESSAGE_IDS_FORMAT = 5

        /** The formats that name a turn's lease, child and link. */
        private val linkedFormats = LEGACY_FORMAT + 1..FORMAT
        private val toolCallList = ListSerializer(ToolCall.serializer())

        fun encode(checkpoint: TurnCheckpoint, owner: TurnOwner?, lineage: TurnLineage = TurnLineage.PLAIN): JsonObject = buildJsonObject {
            put("kaitTurn", FORMAT)
            put("owner", encodeOwner(owner))
            put("leased", lineage.leased)
            put("child", lineage.child?.let(::encodeChild) ?: JsonNull)
            when (checkpoint) {
                is Started -> {
                    put("phase", "started")
                    put("message", checkpoint.message)
                    put("conversationId", checkpoint.conversationId)
                }
                is Model -> {
                    put("phase", "model")
                    checkpoint.progress.encode(this)
                    put("prefix", TurnProgress.encodeMessages(checkpoint.prefix))
                }
                is Committing -> {
                    put("phase", "committing")
                    checkpoint.progress.encode(this)
                    put("text", checkpoint.text)
                    put("finishReason", checkpoint.finishReason.name)
                    put("cleanup", checkpoint.cleanup)
                }
                is Tools -> {
                    put("phase", "tools")
                    checkpoint.progress.encode(this)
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
                    put("link", checkpoint.link?.let(::encodeLink) ?: JsonNull)
                    put("unasked", buildJsonArray { checkpoint.unasked.sorted().forEach { add(JsonPrimitive(it)) } })
                }
            }
        }

        /**
         * The checkpoint in [state]: KAIT-E137 for state no turn wrote, KAIT-E138 for a turn's state this version cannot
         * read, damaged or of another format; never another exception.
         */
        fun decode(runId: String, state: JsonElement): TurnCheckpoint = decodeTurn(runId, state).checkpoint

        /** The checkpoint in [state] with where the turn sits, as [decode] reads it and with the same errors. */
        fun decodeTurn(runId: String, state: JsonElement): DecodedTurn {
            val fields = state as? JsonObject
            if (fields == null || "kaitTurn" !in fields) {
                throw KaitConfigurationException(
                    "KAIT-E137",
                    "Run '$runId' was not started as a turn (by start or streamTurn), so it cannot be resumed as one; " +
                        "nothing was recorded and no tool ran. Resume a run id that start returned, or continue a run " +
                        "your own code wrote with runScope.",
                )
            }
            val format = formatOf(fields)
            if (format == null || format !in LEGACY_FORMAT..FORMAT) {
                throw unreadable(
                    runId, "it is in turn format ${fields["kaitTurn"]}, and this version reads formats $LEGACY_FORMAT to $FORMAT",
                )
            }
            return try {
                val lineage = if (format == LEGACY_FORMAT) TurnLineage.PLAIN else decodeLineage(fields)
                DecodedTurn(strictDecode(fields, format), lineage)
            } catch (e: RuntimeException) {
                throw unreadable(runId, e.message ?: e::class.simpleName ?: "it is damaged", e)
            }
        }

        /**
         * The child link and receipt kept in the finished state of a child run; null for any other state. KAIT-E138
         * when the state names a child but cannot be read.
         */
        fun finishedChild(runId: String, state: JsonElement): Pair<ChildLink, ChildReceipt>? {
            val fields = state as? JsonObject ?: return null
            if (formatOf(fields) !in linkedFormats || fields["child"].let { it == null || it is JsonNull }) return null
            return try {
                require((fields["phase"] as? JsonPrimitive)?.content == "finished") { "its phase is not finished" }
                decodeChild(fields.getValue("child").jsonObject) to decodeReceipt(fields.getValue("receipt").jsonObject)
            } catch (e: RuntimeException) {
                throw unreadable(runId, e.message ?: e::class.simpleName ?: "it is damaged", e)
            }
        }

        fun unreadable(runId: String, why: String, cause: Throwable? = null): KaitConfigurationException =
            KaitConfigurationException(
                "KAIT-E138",
                "Run '$runId' has turn state this version cannot read ($why), so nothing was recorded and no tool ran; " +
                    "the state is damaged or was written by another version of Kait, and the run cannot be resumed. Read " +
                    "its approvals and steps with loadRun to see what happened, then save it as finished and start the " +
                    "work again under a new run id.",
                cause,
            )

        /**
         * Decodes [fields] of [format], throwing on any field that is missing, of the wrong type or out of range. Format
         * 2 has no link; a later one must name one, or null. Before format 4 every call of a tool with an approval needed
         * a person.
         */
        private fun strictDecode(fields: JsonObject, format: Int): TurnCheckpoint {
            fun text(key: String): String? = when (val value = fields[key]) {
                null, JsonNull -> null
                is JsonPrimitive -> value.takeIf { it.isString }?.content ?: throw IllegalArgumentException("$key is not text")
                else -> throw IllegalArgumentException("$key is not text")
            }
            fun progress() = TurnProgress.decode(fields, hasMessageIds = format >= MESSAGE_IDS_FORMAT)
            val phase = text("phase")
            return when {
                phase == "started" -> Started(text("message") ?: throw IllegalArgumentException("message is missing"), text("conversationId"))
                phase == "model" && format != LEGACY_FORMAT ->
                    Model(progress(), TurnProgress.decodeMessages(fields.getValue("prefix")))
                phase == "committing" && format != LEGACY_FORMAT -> Committing(
                    progress(),
                    text("text") ?: throw IllegalArgumentException("text is missing"),
                    FinishReason.valueOf(text("finishReason") ?: throw IllegalArgumentException("finishReason is missing")),
                    flag(fields, "cleanup"),
                ).also { require(it.progress.conversationId != null) { "it saves a conversation it does not name" } }
                phase == "tools" -> {
                    val calls = Json.decodeFromJsonElement(toolCallList, fields.getValue("calls"))
                    fun index(key: String): Int = key.toInt().also { require(it in calls.indices) { "call $key is not one of the step's" } }
                    val declarations = fields.getValue("declarations").jsonArray.map { value ->
                        if (value is JsonNull) null else value.jsonPrimitive.also { require(it.isString) }.content
                    }
                    require(declarations.size == calls.size) { "declarations do not match the calls" }
                    Tools(
                        progress = progress(),
                        calls = calls,
                        visibleTools = fields["visibleTools"]?.takeUnless { it is JsonNull }?.jsonArray?.map { it.jsonPrimitive.content }?.toSet(),
                        results = fields.getValue("results").jsonObject.entries.associate { (key, value) ->
                            val result = value.jsonObject
                            val outcome = ToolCallOutcome.valueOf(result.getValue("outcome").jsonPrimitive.content)
                            index(key) to ToolResult("", result.getValue("text").jsonPrimitive.content, result.getValue("isError").jsonPrimitive.boolean)
                                .withOutcome(outcome)
                        },
                        declarations = declarations,
                        bindings = fields.getValue("bindings").jsonObject.entries.associate { (key, value) ->
                            index(key) to decodeBinding(value.jsonObject)
                        },
                        link = if (format == LEGACY_FORMAT) {
                            null
                        } else {
                            fields.getValue("link").takeUnless { it is JsonNull }?.jsonObject?.let(::decodeLink)?.also { link ->
                                require(link.index in calls.indices) { "the link names call ${link.index}, which is not one of the step's" }
                            }
                        },
                        unasked = if (format < UNASKED_FORMAT) {
                            emptySet()
                        } else {
                            fields.getValue("unasked").jsonArray.map { value ->
                                value.jsonPrimitive.also { require(!it.isString) { "unasked is not a list of calls" } }.int
                                    .also { require(it in calls.indices) { "unasked names call $it, which is not one of the step's" } }
                            }.toSet()
                        },
                    )
                }
                else -> throw IllegalArgumentException("its phase is '$phase'")
            }
        }

        /**
         * The run's state once its turn ended: no history, calls or arguments, only who owned it; a child run keeps its
         * link and the [receipt] its parent reads.
         */
        fun finished(owner: TurnOwner?, lineage: TurnLineage = TurnLineage.PLAIN, receipt: ChildReceipt? = null): JsonObject =
            buildJsonObject {
                put("kaitTurn", FORMAT)
                put("owner", encodeOwner(owner))
                put("phase", "finished")
                val child = lineage.child
                if (child != null) {
                    put("child", encodeChild(child))
                    put("receipt", encodeReceipt(receipt ?: throw IllegalStateException("A finished child run keeps its receipt.")))
                }
            }

        /**
         * The run's [state] once it was given up: only who owned it, and for a child run where it sat, with the [receipt]
         * a run above that goes on still reads.
         */
        fun abandoned(state: JsonElement, receipt: ChildReceipt? = null): JsonObject = buildJsonObject {
            put("kaitTurn", FORMAT)
            put("owner", encodeOwner(ownerOf(state)))
            put("phase", "finished")
            ((state as? JsonObject)?.get("child") as? JsonObject)?.let { child ->
                put("child", child)
                receipt?.let { put("receipt", encodeReceipt(it)) }
            }
        }

        private fun decodeLineage(fields: JsonObject): TurnLineage {
            val leased = flag(fields, "leased")
            val child = fields.getValue("child").takeUnless { it is JsonNull }?.jsonObject?.let(::decodeChild)
            require(child == null || leased) { "a child run is always leased" }
            return TurnLineage(leased, child)
        }

        private fun encodeChild(child: ChildLink): JsonObject = buildJsonObject {
            put("parentId", child.parentId)
            put("step", child.step)
            put("index", child.index)
            put("name", child.name)
            put("binding", child.binding)
            put("depth", child.depth)
        }

        private fun decodeChild(fields: JsonObject): ChildLink {
            val depth = count(fields, "depth")
            require(depth in 1..MAX_CHILD_DEPTH) { "the child depth $depth is not from 1 to $MAX_CHILD_DEPTH" }
            return ChildLink(text(fields, "parentId"), count(fields, "step"), count(fields, "index"), text(fields, "name"), text(fields, "binding"), depth)
        }

        private fun encodeLink(link: ParentLink): JsonObject = buildJsonObject {
            put("index", link.index)
            put("name", link.name)
            put("binding", link.binding)
            put("childId", link.childId)
            put("call", link.ids.call)
            put("traversal", link.ids.traversal)
            put("created", link.created)
            put("recordId", link.recordId)
            put("returned", link.returned)
            put("aliases", buildJsonObject { for ((alias, approvalId) in link.aliases.toSortedMap()) put(alias, approvalId) })
            put("charged", encodeCharge(link.charged))
        }

        private fun decodeLink(fields: JsonObject): ParentLink {
            val childId = text(fields, "childId")
            require(isChildRunId(childId)) { "the link names run '$childId', which is no child run" }
            return ParentLink(
                index = count(fields, "index"),
                name = text(fields, "name"),
                binding = text(fields, "binding"),
                childId = childId,
                ids = CallIds(uuid(fields, "call"), uuid(fields, "traversal")),
                created = flag(fields, "created"),
                recordId = if (fields.getValue("recordId") is JsonNull) null else uuid(fields, "recordId"),
                returned = flag(fields, "returned"),
                aliases = fields.getValue("aliases").jsonObject.mapValues { (_, value) ->
                    value.jsonPrimitive.also { require(it.isString) { "an alias does not name an approval" } }.content
                },
                charged = decodeCharge(fields.getValue("charged").jsonObject),
            )
        }

        private fun encodeCharge(charge: ChildCharge): JsonObject = buildJsonObject {
            put("attempts", charge.attempts)
            put("inputTokens", charge.inputTokens)
            put("outputTokens", charge.outputTokens)
        }

        private fun decodeCharge(fields: JsonObject): ChildCharge =
            ChildCharge(count(fields, "attempts"), countLong(fields, "inputTokens"), countLong(fields, "outputTokens"))

        private fun encodeReceipt(receipt: ChildReceipt): JsonObject = buildJsonObject {
            put("v", 1)
            put("outcome", if (receipt.completed) "completed" else "failed")
            put("text", receipt.text)
            put("code", receipt.code)
            put("charge", encodeCharge(receipt.charge))
            receipt.writes?.let { writes ->
                put(
                    "writes",
                    buildJsonArray {
                        for (write in writes) {
                            add(
                                buildJsonObject {
                                    put("runId", write.runId)
                                    put("tool", write.tool)
                                    put("step", write.step)
                                    put("outcome", write.outcome.name)
                                },
                            )
                        }
                    },
                )
            }
        }

        /** The receipt in [fields]; one written before receipts named the child's writes is read without them. */
        private fun decodeReceipt(fields: JsonObject): ChildReceipt {
            require(count(fields, "v") == 1) { "the receipt is not of version 1" }
            val completed = when (text(fields, "outcome")) {
                "completed" -> true
                "failed" -> false
                else -> throw IllegalArgumentException("the receipt's outcome is neither completed nor failed")
            }
            val code = fields["code"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.also { require(it.isString) { "code is not text" } }?.content
            val writes = fields["writes"]?.jsonArray?.map { value ->
                val write = value.jsonObject
                ChildWrite(
                    text(write, "runId"), text(write, "tool"), text(write, "step"), ToolCallOutcome.valueOf(text(write, "outcome")),
                )
            }
            return ChildReceipt(completed, text(fields, "text"), code, decodeCharge(fields.getValue("charge").jsonObject), writes)
        }

        private fun text(fields: JsonObject, key: String): String =
            fields.getValue(key).jsonPrimitive.also { require(it.isString) { "$key is not text" } }.content

        private fun flag(fields: JsonObject, key: String): Boolean =
            fields.getValue(key).jsonPrimitive.also { require(!it.isString) { "$key is not true or false" } }.boolean

        private fun uuid(fields: JsonObject, key: String): String =
            text(fields, key).also { require(UUID.fromString(it).toString() == it) { "$key is not a lowercase UUID" } }

        private fun count(fields: JsonObject, key: String): Int =
            fields.getValue(key).jsonPrimitive.also { require(!it.isString) { "$key is not a number" } }.int
                .also { require(it >= 0) { "$key is negative" } }

        private fun countLong(fields: JsonObject, key: String): Long =
            fields.getValue(key).jsonPrimitive.also { require(!it.isString) { "$key is not a number" } }.long
                .also { require(it >= 0) { "$key is negative" } }

        /** True when [state] is a turn's, of any format. */
        fun isTurn(state: JsonObject): Boolean = "kaitTurn" in state

        private fun formatOf(state: JsonElement): Int? =
            ((state as? JsonObject)?.get("kaitTurn") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

        /** True when [state] is a turn's state in a format that names a lease and runs only under one; read leniently. */
        fun isLeased(state: JsonElement): Boolean {
            val fields = state as? JsonObject ?: return false
            return formatOf(fields) in linkedFormats &&
                (fields["leased"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true
        }

        /** True when [state] is a turn's state in format 2, from before turns had child runs. */
        fun isLegacy(state: JsonElement): Boolean = formatOf(state) == LEGACY_FORMAT

        /** The run that delegated to the child run [state] is of; null when it is no child run's; read leniently. */
        fun parentOf(state: JsonElement): String? = textAt(state, "child", "parentId")

        /** The child run the turn [state] is of waits for; null when it delegated nothing; read leniently. */
        fun childOf(state: JsonElement): String? = textAt(state, "link", "childId")

        /** The model step the turn [state] is of came to; -1 when it reached none; read leniently. */
        fun stepOf(state: JsonElement): Int =
            ((state as? JsonObject)?.get("step") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: -1

        /** What the turn [state] of run [runId] is of had spent when it was saved; nothing when it cannot be read. */
        fun spentIn(runId: String, state: JsonElement): ChildCharge {
            val progress = try {
                (decode(runId, state) as? Progressed)?.progress
            } catch (unreadable: KaitConfigurationException) {
                null
            }
            return progress?.let { ChildCharge(it.providerAttempts, it.inputTokens, it.outputTokens) } ?: ChildCharge.NONE
        }

        private fun textAt(state: JsonElement, link: String, key: String): String? =
            (((state as? JsonObject)?.get(link) as? JsonObject)?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

        /** The owner a turn's [state] was started for; null when it names none Kait can read, or is no turn's state. */
        fun ownerOf(state: JsonElement): TurnOwner? {
            val owner = ((state as? JsonObject)?.get("owner") as? JsonObject) ?: return null
            val principal = (owner["principal"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            val tenant = (owner["tenant"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            return if (principal.isBlank() || tenant.isBlank()) null else TurnOwner(principal, tenant)
        }

        private fun encodeOwner(owner: TurnOwner?): JsonElement =
            owner?.let { buildJsonObject { put("principal", it.principal); put("tenant", it.tenant) } } ?: JsonNull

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
            fun text(key: String): String = fields.getValue(key).jsonPrimitive.also { require(it.isString) { "$key is not text" } }.content
            return ApprovalBinding(
                text("runId"), StepKey(text("stepId"), fields.getValue("stepVersion").jsonPrimitive.int),
                text("toolName"), text("argumentsHash"), text("principal"), text("tenant"), text("domainVersion"),
            )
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
    val owner: TurnOwner?,
    val rejections: Map<String, TurnCheckpoint.Rejection> = emptyMap(),
    val lineage: TurnLineage = TurnLineage.PLAIN,
) {
    @Volatile
    var paused: List<PendingApproval>? = null

    /** True once a child run of this turn stopped without ending: the turn stays resumable, whatever stopped the child. */
    @Volatile
    var childOpen: Boolean = false

    /** True once a step of this turn was found still started where the turn would have ended: the turn stays open. */
    @Volatile
    var unsettled: Boolean = false

    /**
     * The checkpoint a child agent call of this turn was saved with once it had its result, which a turn that stays at
     * that step keeps: it names the child and holds the result, so a resume reads both and runs nothing again.
     */
    @Volatile
    var delegated: TurnCheckpoint.Tools? = null

    /** Counts what this child run spends against the runs above it; null for a root run. */
    @Volatile
    var above: ChildTally? = null

    /** Where this turn's child runs, at any depth, send their events; null for a turn that is not streamed. */
    @Volatile
    var childEvents: ChildEvents? = null

    /**
     * Saves [checkpoint] as the run's state with [status], at the version this call holds; in a child run, only while
     * every run above it is still held.
     */
    suspend fun save(checkpoint: TurnCheckpoint, status: RunStatus) = save(status) { checkpoint }

    /** [save] with the checkpoint [checkpoint] builds as it is saved, so of two saves the later never holds lower counts. */
    suspend fun save(status: RunStatus, checkpoint: () -> TurnCheckpoint) {
        currentCoroutineContext()[ChildAncestry]?.check()
        durable.mutex.withLock {
            durable.loadOrCreate()
            durable.version = durable.store.saveRun(
                durable.runId, status, TurnCheckpoint.encode(checkpoint(), owner, lineage), durable.version,
            )
        }
    }

    /**
     * What this turn ends with where it would end with [failure], or with its answer when that is null. A turn with a
     * started step does not end, as [finishRun] refuses such a run, because a finished run takes no record of what the
     * step did: it stops with KAIT-E126 (`StepOutcomeUnknown`) naming the step, [failure] suppressed into it, or with
     * a fatal [failure] itself. A turn whose steps cannot be read stays open too.
     */
    suspend fun settledEnd(failure: Throwable?): Throwable? {
        val started = try {
            durable.mutex.withLock { durable.loadOrCreate() }.outcomeUnknown.firstOrNull()
        } catch (e: Throwable) {
            if (isFatal(e)) throw e
            unsettled = true
            return failure?.apply { addSuppressed(e) } ?: e
        }
        if (started == null) return failure
        unsettled = true
        val conflict = stepConflict(
            durable.runId, ExecutionConflictReason.StepOutcomeUnknown, started.step,
            startedHere = durable.startedHere(started.step), leaseUntil = leaseEnd(started),
        )
        return when {
            failure == null -> conflict
            isFatal(failure) -> failure.apply { addSuppressed(conflict) }
            else -> conflict.apply { addSuppressed(failure) }
        }
    }

    /**
     * The writes this turn started that took effect or may have, those of the runs below it included, for the receipt
     * it leaves its parent; [lastStep] is the last of its model steps that may have delegated, -1 when none could.
     */
    suspend fun writes(lastStep: Int): List<ChildWrite> =
        durable.store.writesOf(durable.mutex.withLock { durable.loadOrCreate() }, lastStep)
            .filter { it.mayHaveTakenEffect }

    /**
     * Marks the run finished: its answer was returned and its history saved; it cannot be resumed again. A child run
     * keeps the [receipt] its parent reads, written in the same save.
     */
    suspend fun finish(receipt: ChildReceipt? = null) {
        currentCoroutineContext()[ChildAncestry]?.check()
        durable.mutex.withLock {
            durable.loadOrCreate()
            durable.version = durable.store.saveRun(
                durable.runId, RunStatus.Finished, TurnCheckpoint.finished(owner, lineage, receipt), durable.version,
            )
            durable.recorder?.finished = true
        }
    }
}

/** A turn's checkpoint as read from its run's state, with where the turn sits. */
internal class DecodedTurn(val checkpoint: TurnCheckpoint, val lineage: TurnLineage)

/**
 * The per-run counter of each built-in limit middleware in [middleware], by a key that names its position, so a turn
 * resumed by another agent instance, whose middleware were numbered otherwise, counts on from the same numbers.
 */
internal fun limitCounters(middleware: List<AgentMiddleware<*>>): Map<String, String> =
    middleware.withIndex().mapNotNull { (index, mw) ->
        when (mw) {
            is ModelCallLimitMiddleware<*> -> "modelCalls@$index" to mw.counterName
            is ToolCallLimitMiddleware<*> -> (mw.tool?.let { "toolCalls:$it@$index" } ?: "toolCalls@$index") to mw.counterName
            else -> null
        }
    }.toMap()

/**
 * Counts in [run] the calls of the resumed step [at] that reached their handler after the turn's last save. They are read
 * back from their steps in [stored] without the middleware, so the limits in [middleware] would not see them again.
 */
internal fun countRecorded(run: LoopRun, middleware: List<AgentMiddleware<*>>, at: TurnCheckpoint.Tools, stored: StoredRun) {
    val ran = at.calls.filterIndexed { index, _ ->
        index !in at.results && stored.stepRecord(turnStep(at.progress.step, index))?.intent != null
    }
    for (limit in middleware.filterIsInstance<ToolCallLimitMiddleware<*>>()) {
        run.counter(limit.counterName).addAndGet(ran.count { limit.counts(it.name) })
    }
}

/** Refuses a cap in [middleware] on a tool that is not one of [tools]: it would never count anything. */
internal fun requireCappedTools(middleware: List<AgentMiddleware<*>>, tools: Set<String>) {
    for (limit in middleware.filterIsInstance<ToolCallLimitMiddleware<*>>()) {
        val tool = limit.tool ?: continue
        if (tool !in tools) {
            throw KaitConfigurationException(
                "KAIT-E216",
                "toolCallLimitMiddleware(\"$tool\", ${limit.maxToolCalls}) caps a tool this agent does not have, so it would never " +
                    "count a call. Its tools are: ${tools.joinToString().ifEmpty { "none" }}.",
            )
        }
    }
}

/** True for the middleware Kait adds or provides whose hooks have no effect outside the run, unlike an application's. */
internal fun AgentMiddleware<*>.isBuiltIn(): Boolean =
    this is RetryMiddleware<*> || this is ModelCallLimitMiddleware<*> || this is ToolCallLimitMiddleware<*> ||
        this is BudgetMiddleware<*> || this is ChildRegistration<*>

/** The step id of tool call [index] of model step [step] of a turn: where its approval and its write are recorded. */
internal fun turnStepId(step: Int, index: Int): String = "tool-call:$step:$index"

/** The step of tool call [index] of model step [step] of a turn. */
internal fun turnStep(step: Int, index: Int): StepKey = StepKey(turnStepId(step, index), 0)

/** The model step of a turn whose tool call this step is of; null for a step of another kind. */
internal fun StepKey.modelStep(): Int? = id.removePrefix("tool-call:").takeIf { it != id }?.substringBefore(':')?.toIntOrNull()

/** True once a write was started in the model step that [call], the step of one of its calls, is of; a refusal has no intent. */
internal fun StoredRun.wroteIn(call: StepKey): Boolean {
    val calls = call.id.substringBeforeLast(':') + ":"
    return steps.any { it.intent != null && it.step.id.startsWith(calls) }
}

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

/**
 * How [checkpointer] saves a conversation: `compareAndSet` against the version a turn loaded, `lastWriterWins`, or
 * null without a checkpointer. A turn resumes only under the mode it loaded its history with.
 */
internal fun historyMode(checkpointer: Checkpointer?): String? = when (checkpointer?.versioning) {
    null -> null
    is CheckpointVersioning.CompareAndSet -> COMPARE_AND_SET
    CheckpointVersioning.LastWriterWins -> "lastWriterWins"
}

/** [historyMode] of a checkpointer that saves only against the version a turn loaded. */
internal const val COMPARE_AND_SET: String = "compareAndSet"

/** KAIT-E221: the agent resuming run [runId] is not set up as the one that paused it, as [what] says; nothing ran. */
internal fun changedSetup(runId: String, what: String): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E221",
    "Run '$runId' paused under another agent setup: $what. Nothing was recorded and no tool ran. Resume it with an " +
        "agent built as the one that started it (the same tools, each declared as before, and the same kind of " +
        "checkpointer), or leave the run and start the work again under a new run id.",
)
