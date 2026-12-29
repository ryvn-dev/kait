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
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.canonicalArgumentsHash
import dev.ryvn.kait.contentPartFromJson
import dev.ryvn.kait.toJson
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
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

/**
 * What a turn keeps in its run's state between calls of start and resume, as format 6 of the run snapshot's opaque
 * JSON: [Started] until its first model request, [Model] from each provider attempt on, [Tools] from the moment a
 * step's tool calls are known until the next request, with the step's calls and the results of the calls that already
 * have one, and [Committing] once its answer was accepted and its conversation is being saved. A turn whose message came
 * with files also names them, in every state it is ever saved in, so they are kept as long as its run is. Earlier formats are read
 * as they were written: format 5 without how its calls ended, format 4 also without message ids, format 3 also without the
 * calls that needed no person, format 2 also without a lease, a child or a link, and only as [Started] and [Tools].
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
                .withToolCalls(told(runId, progress.settledWithEnds(stored = null), progress.children))
                .withAllToolCallsRecorded(progress.settledFrom == 0)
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
        /** The calls to a tool that writes, as declared when the step's calls became known; null before a turn kept them. */
        val writeCalls: Set<Int>? = null,
        /** The calls that need a person because they go over limits of their tool, as decided when the step's calls became known. */
        val overLimit: Map<Int, OverLimit> = emptyMap(),
    ) : Progressed {
        fun withLink(link: ParentLink?): Tools = with(link = link)

        fun withProgress(progress: TurnProgress): Tools = with(progress = progress)

        fun withUnasked(unasked: Set<Int>): Tools = with(unasked = unasked)

        fun withOverLimit(overLimit: Map<Int, OverLimit>): Tools = with(overLimit = overLimit)

        private fun with(
            progress: TurnProgress = this.progress,
            link: ParentLink? = this.link,
            unasked: Set<Int> = this.unasked,
            overLimit: Map<Int, OverLimit> = this.overLimit,
        ): Tools = Tools(progress, calls, visibleTools, results, declarations, bindings, link, unasked, writeCalls, overLimit)
    }

    /**
     * A rejection's [message] as [by] gave it to resume; the model reads it only when the approval was denied by [by].
     * It is never kept in the run's state: the denial recorded for the call carries it.
     */
    class Rejection(val by: String, val message: String)

    companion object {
        const val FORMAT: Int = 6
        private const val LEGACY_FORMAT = 2

        /** The first format that names the calls which needed no person. */
        private const val UNASKED_FORMAT = 4

        /** The first format that names each message by an id. */
        const val MESSAGE_IDS_FORMAT: Int = 5

        /** The first format that keeps how each call ended, and says what a reader has to know. */
        const val SETTLED_FORMAT: Int = 6

        /** Required of the reader of a turn that has not asked its model yet and whose message came with files. */
        private const val MESSAGE_FILES = "messageFiles"

        private val configName = Regex("[0-9a-f]{64}")
        private val toolCallList = ListSerializer(ToolCall.serializer())

        /**
         * The state of a turn at [checkpoint] that runs under the configuration [config], the hash of its agent's manifest;
         * with [stop], the request it stopped there for. [files] are those that came with the turn's message.
         */
        fun encode(
            checkpoint: TurnCheckpoint,
            owner: TurnOwner?,
            config: String,
            lineage: TurnLineage = TurnLineage.PLAIN,
            stop: StopSeen? = null,
            files: List<FileContentPart> = emptyList(),
        ): JsonObject = buildJsonObject {
            // Until the first model request only this field names them; from then on the messages do too.
            putFormat(if (checkpoint is Started && files.isNotEmpty()) listOf(MESSAGE_FILES) else emptyList())
            put("config", config)
            put("owner", encodeOwner(owner))
            putFiles(files)
            put("leased", lineage.leased)
            put("child", lineage.child?.let(::encodeChild) ?: JsonNull)
            stop?.let { put("stop", it.encode()) }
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
                                        putPartsAndNext(result.content)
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
                    put("writeCalls", buildJsonArray { checkpoint.writeCalls.orEmpty().sorted().forEach { add(JsonPrimitive(it)) } })
                    if (checkpoint.overLimit.isNotEmpty()) {
                        put(
                            "overLimit",
                            buildJsonObject {
                                for ((index, over) in checkpoint.overLimit.toSortedMap()) {
                                    put(
                                        index.toString(),
                                        buildJsonObject {
                                            put("limits", buildJsonArray { over.limits.sorted().forEach { add(JsonPrimitive(it)) } })
                                            put("reason", over.reason)
                                        },
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }

        /** The format of every state this version writes, and what a reader [must] know beside it: a version that does not refuses the turn. */
        private fun JsonObjectBuilder.putFormat(must: List<String> = emptyList()) {
            put("kaitTurn", FORMAT)
            put("requires", buildJsonArray { must.forEach { add(JsonPrimitive(it)) } })
        }

        private fun JsonObjectBuilder.putFiles(files: List<FileContentPart>) {
            if (files.isNotEmpty()) put("files", buildJsonArray { files.forEach { add(it.toJson()) } })
        }

        private fun decodeFiles(fields: JsonObject): List<FileContentPart> = fields["files"]?.jsonArray.orEmpty().map { value ->
            contentPartFromJson(value.jsonObject) as? FileContentPart ?: throw IllegalArgumentException("files names a part that is no file")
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
                if (format >= SETTLED_FORMAT) requireKnown(fields)
                val lineage = if (format == LEGACY_FORMAT) TurnLineage.PLAIN else decodeLineage(fields)
                DecodedTurn(strictDecode(fields, format), lineage, format, decodeFiles(fields))
            } catch (e: RuntimeException) {
                throw unreadable(runId, e.message ?: e::class.simpleName ?: "it is damaged", e)
            }
        }

        /** Throws unless this version knows all that [fields], of a format that says so, requires of its reader. */
        private fun requireKnown(fields: JsonObject) {
            val required = fields.getValue("requires").jsonArray.map { value ->
                value.jsonPrimitive.also { require(it.isString) { "requires is not a list of names" } }.content
            }
            val unknown = required - MESSAGE_FILES
            require(unknown.isEmpty()) { "it requires ${unknown.joinToString { "'$it'" }}, which this version does not know" }
            fields["stop"]?.takeUnless { it is JsonNull }?.let { StopSeen.decode(it.jsonObject) }
        }

        /**
         * The child link and receipt kept in the finished state of a child run; null for any other state. KAIT-E138
         * when the state names a child but cannot be read.
         */
        fun finishedChild(runId: String, state: JsonElement): Pair<ChildLink, ChildReceipt>? {
            val fields = state as? JsonObject ?: return null
            val format = formatOf(fields) ?: return null
            if (format <= LEGACY_FORMAT || fields["child"].let { it == null || it is JsonNull }) return null
            return try {
                require(format <= FORMAT) { "it is in turn format $format, and this version reads formats $LEGACY_FORMAT to $FORMAT" }
                if (format >= SETTLED_FORMAT) requireKnown(fields)
                val phase = (fields["phase"] as? JsonPrimitive)?.content
                require(phase == "finished" || phase == "abandoned") { "its phase is not finished" }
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
            fun progress() = TurnProgress.decode(fields, format)
            val phase = text("phase")
            require(format < SETTLED_FORMAT || text("config")?.matches(configName) == true) { "config is no configuration's name" }
            return when {
                phase == "started" -> Started(text("message") ?: throw IllegalArgumentException("message is missing"), text("conversationId"))
                phase == "model" && format != LEGACY_FORMAT ->
                    Model(progress(), TurnProgress.decodeMessages(fields.getValue("prefix")))
                phase == "committing" && format != LEGACY_FORMAT -> Committing(
                    progress(),
                    text("text") ?: throw IllegalArgumentException("text is missing"),
                    FinishReason.valueOf(text("finishReason") ?: throw IllegalArgumentException("finishReason is missing")),
                    flagIn(fields, "cleanup"),
                ).also { require(it.progress.conversationId != null) { "it saves a conversation it does not name" } }
                phase == "tools" -> {
                    val calls = Json.decodeFromJsonElement(toolCallList, fields.getValue("calls"))
                    fun index(key: String): Int = key.toInt().also { require(it in calls.indices) { "call $key is not one of the step's" } }
                    val declarations = fields.getValue("declarations").jsonArray.map { value ->
                        if (value is JsonNull) null else value.jsonPrimitive.also { require(it.isString) }.content
                    }
                    require(declarations.size == calls.size) { "declarations do not match the calls" }
                    fun callsIn(key: String): Set<Int> = fields.getValue(key).jsonArray.map { value ->
                        value.jsonPrimitive.also { require(!it.isString) { "$key is not a list of calls" } }.int
                            .also { require(it in calls.indices) { "$key names call $it, which is not one of the step's" } }
                    }.toSet()
                    val at = Tools(
                        progress = progress(),
                        calls = calls,
                        visibleTools = fields["visibleTools"]?.takeUnless { it is JsonNull }?.jsonArray?.map { it.jsonPrimitive.content }?.toSet(),
                        results = fields.getValue("results").jsonObject.entries.associate { (key, value) ->
                            val result = value.jsonObject
                            val outcome = ToolCallOutcome.valueOf(result.getValue("outcome").jsonPrimitive.content)
                            index(key) to ToolResult("", "", result.getValue("isError").jsonPrimitive.boolean)
                                .withContent(contentIn(result, result.getValue("text").jsonPrimitive.content))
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
                        unasked = if (format < UNASKED_FORMAT) emptySet() else callsIn("unasked"),
                        writeCalls = if (format < SETTLED_FORMAT) null else callsIn("writeCalls"),
                        overLimit = fields["overLimit"]?.jsonObject.orEmpty().entries.associate { (key, value) ->
                            val names = value.jsonObject.getValue("limits").jsonArray.map { name ->
                                name.jsonPrimitive.also { require(it.isString) { "overLimit names a limit that is no text" } }.content
                            }
                            index(key) to OverLimit(names.toSet(), textIn(value.jsonObject, "reason"))
                        },
                    )
                    if (format < SETTLED_FORMAT) at.withProgress(at.progress.withCallsFrom(at.firstSettledStep(), at.linkedChildren(), at.heldByLink())) else at
                }
                else -> throw IllegalArgumentException("its phase is '$phase'")
            }
        }

        /** The first model step an earlier format's [this] can keep all calls of: the next one when a call of its own already ended. */
        private fun Tools.firstSettledStep(): Int = progress.step + if (results.isEmpty()) 0 else 1

        /** The counts of an earlier format's [this], in which the call that handed work to a child run holds what it counted. */
        private fun Tools.heldByLink(): Map<String, LimitCount> {
            val index = link?.index?.takeIf { it !in results } ?: return progress.limits
            return progress.limits.withHeld(CallPosition(progress.step, index), calls[index].name)
        }

        private fun Tools.linkedChildren(): List<ChildCall> =
            listOfNotNull(link?.let { ChildCall(CallPosition(progress.step, it.index), it.childId) })

        /**
         * The run's state once its turn ended under the configuration [config]: no history, calls or arguments, only who
         * owned it, the calls of its last reply it had [notStarted], and the runs it handed work to ([children]; null when it
         * does not know all of them), and the [files] that came with its message, which stay as long as the run does. A child
         * run keeps its link and the [receipt] its parent reads. [stop] is the request that ended it before it had an answer.
         */
        fun finished(
            owner: TurnOwner?,
            config: String,
            lineage: TurnLineage = TurnLineage.PLAIN,
            receipt: ChildReceipt? = null,
            notStarted: List<NotStartedCall> = emptyList(),
            children: List<ChildCall>? = null,
            stop: StopSeen? = null,
            files: List<FileContentPart> = emptyList(),
        ): JsonObject = buildJsonObject {
            putFormat()
            put("config", config)
            put("owner", encodeOwner(owner))
            putFiles(files)
            put("phase", "finished")
            stop?.let { put("stop", it.encode()) }
            putCalls(notStarted, children)
            val child = lineage.child
            if (child != null) {
                put("child", encodeChild(child))
                put("receipt", encodeReceipt(receipt ?: throw IllegalStateException("A finished child run keeps its receipt.")))
            }
        }

        /**
         * The state of run [stored] once its turn was given up [by] `finishRun` or `expiry`, null for a child run whose call
         * went on without it: what [finished] keeps, as far as the state it stopped in says it, and for a child run where it
         * sat, with the [receipt] a run above that goes on still reads. [stop] is the request it was given up for.
         */
        fun abandoned(stored: StoredRun, by: String?, receipt: ChildReceipt? = null, stop: StopSeen? = null): JsonObject = buildJsonObject {
            val state = stored.run.state
            putFormat()
            ((state as? JsonObject)?.get("config") as? JsonPrimitive)?.takeIf { it.isString }?.let { put("config", it) }
            put("owner", encodeOwner(ownerOf(state)))
            (state as? JsonObject)?.get("files")?.let { put("files", it) }
            put("phase", "abandoned")
            by?.let { put("by", it) }
            stop?.let { put("stop", it.encode()) }
            val stopped = try {
                decode(stored.run.runId, state)
            } catch (unreadable: KaitConfigurationException) {
                null
            }
            if (stopped != null) putCalls((stopped as? Tools)?.notStarted(stored).orEmpty(), (stopped as? Progressed).knownChildren())
            ((state as? JsonObject)?.get("child") as? JsonObject)?.let { child ->
                put("child", child)
                receipt?.let { put("receipt", encodeReceipt(it)) }
            }
        }

        /**
         * The calls that the turn [stored] holds had not started and the runs it handed work to: as its finished state lists
         * them, or as the checkpoint of an open one says. Nothing of a run that is no turn's or cannot be read, and no runs where
         * the state does not know them.
         */
        fun leftIn(stored: StoredRun): Pair<List<NotStartedCall>, List<String>> {
            val state = stored.run.state as? JsonObject
            if (state == null || !isTurn(state)) return emptyList<NotStartedCall>() to emptyList()
            return try {
                if (stored.run.status == RunStatus.Finished) {
                    state["notStarted"]?.jsonArray.orEmpty().map { NotStartedCall.decode(it.jsonObject) } to
                        state["children"]?.jsonArray.orEmpty().map { ChildCall.decode(it.jsonObject).runId }
                } else {
                    val open = decode(stored.run.runId, state) as? Progressed
                    val children = open?.progress?.children.orEmpty().map { it.runId } + listOfNotNull((open as? Tools)?.link?.childId)
                    (open as? Tools)?.notStarted(stored).orEmpty() to children.distinct()
                }
            } catch (unreadable: RuntimeException) {
                emptyList<NotStartedCall>() to emptyList()
            }
        }

        /** The model step the run whose state is [state] came to request [id] at; null when the state does not name it. */
        fun stopStepIn(state: JsonElement, id: String): Int? =
            ((state as? JsonObject)?.get("stop") as? JsonObject)?.takeIf { stopIdIn(state) == id }
                ?.let { (it["step"] as? JsonPrimitive)?.takeUnless { step -> step.isString }?.intOrNull }

        private fun JsonObjectBuilder.putCalls(notStarted: List<NotStartedCall>, children: List<ChildCall>?) {
            children?.let { runs -> put("children", buildJsonArray { runs.forEach { add(it.encode()) } }) }
            put("notStarted", buildJsonArray { notStarted.forEach { add(it.encode()) } })
        }

        /** The runs a turn that stopped here handed work to; null when it does not know those of its earlier steps. */
        private fun Progressed?.knownChildren(): List<ChildCall>? =
            if (this == null) emptyList() else progress.children.takeIf { progress.settledFrom == 0 }

        /** The calls of this step that [stored] and the step itself hold nothing of but that the model made them. */
        private fun Tools.notStarted(stored: StoredRun): List<NotStartedCall> {
            val known = progress.settled.map { it.at } + progress.children.map { it.at }
            return OpenReply(progress.step, calls, results.keys).notStarted(stored, known.toSet()) { index ->
                writeCalls?.let { index in it }.takeIf { declarations[index] != null }
            }
        }

        private fun decodeLineage(fields: JsonObject): TurnLineage {
            val leased = flagIn(fields, "leased")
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
            child.scopeStep?.let { step ->
                put("stepId", step.id)
                put("version", step.version)
            }
        }

        private fun decodeChild(fields: JsonObject): ChildLink {
            val depth = countIn(fields, "depth")
            require(depth in 1..MAX_CHILD_DEPTH) { "the child depth $depth is not from 1 to $MAX_CHILD_DEPTH" }
            val scopeStep = if (fields["stepId"].let { it == null || it is JsonNull }) null else StepKey(textIn(fields, "stepId"), countIn(fields, "version"))
            return ChildLink(
                textIn(fields, "parentId"), countIn(fields, "step"), countIn(fields, "index"), textIn(fields, "name"),
                textIn(fields, "binding"), depth, scopeStep,
            )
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
            val childId = textIn(fields, "childId")
            require(isChildRunId(childId)) { "the link names run '$childId', which is no child run" }
            return ParentLink(
                index = countIn(fields, "index"),
                name = textIn(fields, "name"),
                binding = textIn(fields, "binding"),
                childId = childId,
                ids = CallIds(uuidIn(fields, "call"), uuidIn(fields, "traversal")),
                created = flagIn(fields, "created"),
                recordId = if (fields.getValue("recordId") is JsonNull) null else uuidIn(fields, "recordId"),
                returned = flagIn(fields, "returned"),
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
            ChildCharge(countIn(fields, "attempts"), countLongIn(fields, "inputTokens"), countLongIn(fields, "outputTokens"))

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
            require(countIn(fields, "v") == 1) { "the receipt is not of version 1" }
            val completed = when (textIn(fields, "outcome")) {
                "completed" -> true
                "failed" -> false
                else -> throw IllegalArgumentException("the receipt's outcome is neither completed nor failed")
            }
            val code = fields["code"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.also { require(it.isString) { "code is not text" } }?.content
            val writes = fields["writes"]?.jsonArray?.map { value ->
                val write = value.jsonObject
                ChildWrite(
                    textIn(write, "runId"), textIn(write, "tool"), textIn(write, "step"), ToolCallOutcome.valueOf(textIn(write, "outcome")),
                )
            }
            return ChildReceipt(completed, textIn(fields, "text"), code, decodeCharge(fields.getValue("charge").jsonObject), writes)
        }

        /** True when [state] is a turn's, of any format. */
        fun isTurn(state: JsonObject): Boolean = "kaitTurn" in state

        private fun formatOf(state: JsonElement): Int? =
            ((state as? JsonObject)?.get("kaitTurn") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

        /** True when [state] is a turn's state in a format that names a lease and runs only under one; read leniently. */
        fun isLeased(state: JsonElement): Boolean {
            val fields = state as? JsonObject ?: return false
            return formatOf(fields).let { it != null && it > LEGACY_FORMAT } &&
                (fields["leased"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true
        }

        /** True when [state] is a turn's state in format 2, from before turns had child runs. */
        fun isLegacy(state: JsonElement): Boolean = formatOf(state) == LEGACY_FORMAT

        /** The run that delegated to the child run [state] is of; null when it is no child run's; read leniently. */
        fun parentOf(state: JsonElement): String? = textAt(state, "child", "parentId")

        /** The step of a run scope whose turn [state] is; null for any other run's; read leniently. */
        fun scopeStepOf(state: JsonElement): StepKey? {
            val child = (state as? JsonObject)?.get("child") as? JsonObject
            val id = child.textField("stepId")?.takeIf { it.isNotBlank() } ?: return null
            return child.numberField("version")?.takeIf { it >= 0 }?.let { StepKey(id, it) }
        }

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

        /** The hash of the configuration a turn's [state] was saved under; null when it names none; read leniently. */
        fun configOf(state: JsonElement): String? = (state as? JsonObject).textField("config")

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
    /** The name of the configuration this turn's agent runs under. */
    private val config: String,
    val rejections: Map<String, TurnCheckpoint.Rejection> = emptyMap(),
    val lineage: TurnLineage = TurnLineage.PLAIN,
    /** The status and turn format of the state [restored] was read from; null for a new turn. */
    val restoredAs: StoredAs? = null,
    /** The files that came with the turn's message. */
    val files: List<FileContentPart> = emptyList(),
) {
    /** The status a resumed turn was stored with, and the format its state was in. */
    class StoredAs(val status: RunStatus, val format: Int)

    init {
        durable.stopsWith = lineage.child?.parentId
    }

    /** The checkpoint this turn stops at when it is asked to stop where it is now; null before anything of it can start. */
    @Volatile
    var stopsAt: (suspend () -> TurnCheckpoint)? = null

    /** The request that a child run of this turn stopped for and can go on from, while this turn itself may have none. */
    @Volatile
    var stoppedBelow: StopRequest? = null

    /** The request this turn came to and has to stop for; null while nobody asked. */
    val stopping: StopRequest? get() = durable.stopping ?: stoppedBelow

    /** The request this turn stopped for, once that is saved. */
    @Volatile
    var stopped: StopRequest? = null

    /** True while a resumed turn is still stored as it rested: until its first save. */
    @Volatile
    private var resting: Boolean = restoredAs?.status == RunStatus.Waiting

    /** True while the turn's stored state is of an earlier format: until this version saves it for the first time. */
    @Volatile
    var outdated: Boolean = restoredAs != null && restoredAs.format < TurnCheckpoint.FORMAT
        private set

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
     * every run above it is still held. The state names this call's configuration, so the run's record names it too.
     */
    suspend fun save(checkpoint: TurnCheckpoint, status: RunStatus, stop: StopSeen? = null) = save(status, stop) { checkpoint }

    /** [save] with the checkpoint [checkpoint] builds as it is saved, so of two saves the later never holds lower counts. */
    suspend fun save(status: RunStatus, stop: StopSeen? = null, checkpoint: () -> TurnCheckpoint) {
        currentCoroutineContext()[ChildAncestry]?.check()
        durable.mutex.withLock {
            durable.loadOrCreate()
            durable.version = durable.store.saveRun(
                durable.runId, status, TurnCheckpoint.encode(checkpoint(), owner, config, lineage, stop, files), durable.version,
            )
            outdated = false
            resting = false
        }
        durable.recorder?.useConfiguration()
    }

    /**
     * True when the turn is stored as [paused], in an earlier format, and waits for the same approvals still: such a turn is
     * left as it is, so the version that paused it can go on with it as long as nobody else did.
     */
    fun stillWaitsAs(paused: TurnCheckpoint.Tools): Boolean {
        val stored = restored as? TurnCheckpoint.Tools ?: return false
        return outdated && restoredAs?.status == RunStatus.Waiting && stored.progress.step == paused.progress.step &&
            stored.results.keys == paused.results.keys && stored.bindings == paused.bindings && stored.unasked == paused.unasked
    }

    /** Whether [touch] still saves: the turn is stored in an earlier format, or as at rest. */
    val untouched: Boolean get() = outdated || resting

    /**
     * Saves a resumed turn as [checkpoint] in this version's format and as Running, once: before it asks the model, calls a
     * handler or touches a child run. From then on an earlier version refuses the turn, so it never runs on without what this
     * one keeps in it, and a request to stop it finds it at work, not at rest.
     */
    suspend fun touch(checkpoint: () -> TurnCheckpoint) {
        if (untouched) save(RunStatus.Running, checkpoint = checkpoint)
    }

    /** What the turn's state says of the request it came to, read at the store's time; null when only a run below it has one. */
    suspend fun stopSeen(step: Int): StopSeen? = durable.stopping?.let { StopSeen(it.id, it.ending, step, durable.store.now().toEpochMilli()) }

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
        val conflict = openStepConflict(durable.runId, started, startedHere = durable.startedHere(started.step))
        return when {
            failure == null -> conflict
            isFatal(failure) -> failure.apply { addSuppressed(conflict) }
            else -> conflict.apply { addSuppressed(failure) }
        }
    }

    /** The steps of this turn that were started and have no end; empty when the store does not answer now. */
    suspend fun openSteps(): List<StepRecord.Started> = try {
        durable.mutex.withLock { durable.loadOrCreate() }.outcomeUnknown
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        emptyList()
    }

    /**
     * The writes this turn started that took effect or may have, those of the runs below it included, for the receipt
     * it leaves its parent; [lastStep] is the last of its model steps that may have delegated, -1 when none could.
     */
    suspend fun writes(lastStep: Int): List<ChildWrite> =
        durable.store.writesOf(durable.mutex.withLock { durable.loadOrCreate() }, lastStep)
            .filter { it.mayHaveTakenEffect }

    /**
     * Marks the run finished: its answer was returned and its history saved; it cannot be resumed again. It keeps what
     * [notStarted] says of the run and the [children] it handed work to, and a child run the [receipt] its parent reads,
     * written in the same save; with [stop], the request that ended it without an answer.
     */
    suspend fun finish(
        receipt: ChildReceipt?,
        children: List<ChildCall>?,
        stop: StopSeen? = null,
        notStarted: (StoredRun) -> List<NotStartedCall>,
    ) {
        currentCoroutineContext()[ChildAncestry]?.check()
        durable.recorder?.useConfigurationToFinish()
        durable.mutex.withLock {
            val stored = durable.loadOrCreate()
            durable.version = durable.store.saveRun(
                durable.runId, RunStatus.Finished,
                TurnCheckpoint.finished(owner, config, lineage, receipt, notStarted(stored), children, stop, files), durable.version,
            )
            durable.recorder?.finished = true
        }
    }
}

/** A turn's checkpoint as read from its run's state, with where the turn sits, the [format] the state is in and the [files] of its message. */
internal class DecodedTurn(val checkpoint: TurnCheckpoint, val lineage: TurnLineage, val format: Int, val files: List<FileContentPart>)

/**
 * Refuses a cap in [middleware] on a tool that is not one of [tools]: it would never count anything. An agent that
 * [readsOn] in the outputs it cut has [READ_TOOL_OUTPUT] too.
 */
internal fun requireCappedTools(middleware: List<AgentMiddleware<*>>, tools: Set<String>, readsOn: Boolean) {
    for (limit in middleware.filterIsInstance<ToolCallLimitMiddleware<*>>()) {
        val tool = limit.tool ?: continue
        if (tool !in tools && !(readsOn && tool == READ_TOOL_OUTPUT)) {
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
        this is BudgetMiddleware<*> || this is StoredBudgetMiddleware<*> || this is ChildRegistration<*>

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
