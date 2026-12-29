@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.RunStops
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.io.IOException
import java.math.BigDecimal
import java.time.Instant
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration

/** One call of a tool as the played model makes it. */
internal data class MoveCall(val tool: String, val arguments: JsonObject) {
    override fun toString(): String = "$tool $arguments"

    /** The call as a replay names it: `refund(order=o1, amount=75)`. */
    fun compact(): String = "$tool(" + arguments.entries.joinToString(", ") { (name, value) -> "$name=${compactValue(value)}" } + ")"

    private companion object {
        val bare = Regex("[A-Za-z0-9_.:/@-]+")
        val literal = Regex("-?[0-9].*|true|false|null")

        /** A text that cannot be taken for anything else stands as it is; any other value stands as JSON. */
        fun compactValue(value: JsonElement): String =
            if (value is JsonPrimitive && value.isString && bare.matches(value.content) && !literal.matches(value.content)) value.content else value.toString()
    }
}

/** One thing a sequence is made of; [cost] is what it counts towards the length of a sequence. */
internal sealed interface Move {
    val cost: Int

    /** The move as a replay names it. */
    fun compact(): String

    /** One reply of the model with [calls]. */
    data class Reply(val calls: List<MoveCall>) : Move {
        override val cost: Int get() = calls.size

        override fun compact(): String = calls.joinToString(" + ") { it.compact() }

        override fun toString(): String =
            if (calls.size == 1) "the model calls ${calls[0]}" else "the model calls, in one reply, ${calls.joinToString(" and ")}"
    }

    /** The model answers with text, so that what it does next is in a new turn. */
    data object EndTurn : Move {
        override val cost: Int get() = 1

        override fun compact(): String = END_TURN

        override fun toString(): String = "the model ends its turn"
    }

    data class Happens(val event: MoveEvent) : Move {
        override val cost: Int get() = 1

        override fun compact(): String = event.id

        override fun toString(): String = event.says
    }

    companion object {
        const val END_TURN = "end-turn"
        const val THEN = " > "
    }
}

/**
 * The calls a tool can be made with: the values of [seeds] for each argument of its schema, and for an argument without
 * a seed what the schema allows. [notes] says what was cut and what was made up.
 */
internal class MoveValues(private val seeds: Map<String, List<Any>>, private val perTool: Int) {
    val notes = linkedSetOf<String>()

    fun callsOf(tool: ToolSpec): List<MoveCall> {
        val all = objects(tool.name, tool.parameters).distinct()
        if (all.size > perTool) notes += "${tool.name}: $perTool of ${all.size} combinations of its values were used (valuesPerTool)"
        return all.take(perTool).map { MoveCall(tool.name, it) }
    }

    /** Every call the seeds give for [tool], the ones [callsOf] cuts too. */
    fun allCallsOf(tool: ToolSpec): List<MoveCall> = objects(tool.name, tool.parameters).distinct().map { MoveCall(tool.name, it) }

    /** A value that fits [schema], for a reply that must have a form. */
    fun sample(schema: JsonObject): JsonElement = values("reply", "reply", schema, required = true).firstOrNull() ?: JsonNull

    private fun objects(tool: String, schema: JsonObject): List<JsonObject> {
        val required = (schema["required"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        var made = listOf(JsonObject(emptyMap()))
        for ((name, property) in (schema["properties"] as? JsonObject).orEmpty()) {
            val choices = values(tool, name, property as? JsonObject ?: JsonObject(emptyMap()), name in required)
            if (choices.isNotEmpty()) made = made.flatMap { one -> choices.map { JsonObject(one + (name to it)) } }
        }
        return made
    }

    /** The values of one argument; none leaves an argument out that is not required. */
    private fun values(tool: String, name: String, declared: JsonObject, required: Boolean): List<JsonElement> {
        val schema = (declared["anyOf"] as? JsonArray)?.mapNotNull { it as? JsonObject }?.firstOrNull { it.text("type") != "null" } ?: declared
        val type = schema.text("type")
        if (type == "array") {
            return values(tool, name, schema["items"] as? JsonObject ?: JsonObject(emptyMap()), required).map { JsonArray(listOf(it)) }
        }
        val given = seeds["$tool.$name"] ?: seeds[name]
        if (given != null) return given.flatMap { around(it, type) }.map { typed(it, type, "$tool.$name") }.distinct()
        if (type == "object") return if (required) objects(tool, schema) else emptyList()
        if (!required) return emptyList()
        (schema["enum"] as? JsonArray)?.let { return it.toList() }
        if (type != "boolean") notes += "$tool.$name has no seed: ${if (type == "integer" || type == "number") "1" else "\"text\""} was used"
        return when (type) {
            "boolean" -> listOf(JsonPrimitive(true), JsonPrimitive(false))
            "integer", "number" -> listOf(JsonPrimitive(1))
            else -> listOf(JsonPrimitive("text"))
        }
    }

    /** A whole number of 2 or more also gives its two halves and the number just under it. */
    private fun around(seed: Any, type: String?): List<Any> {
        val whole = (seed as? Number)?.toString()?.toBigDecimalOrNull()?.takeIf { it.stripTrailingZeros().scale() <= 0 }?.toLong()
        if (whole == null || whole < 2 || type == "string" || type == "boolean") return listOf(seed)
        return listOf(whole, whole / 2, whole - whole / 2, whole - 1)
    }

    private fun typed(value: Any, type: String?, where: String): JsonElement = when {
        value is JsonElement -> value
        type == "integer" -> JsonPrimitive(
            requireNotNull(value.toString().toBigDecimalOrNull()?.takeIf { it.stripTrailingZeros().scale() <= 0 }) {
                "searchMoves: the seed $value for $where is not a whole number, and the tool's schema asks for one."
            }.toLong(),
        )
        type == "number" -> JsonPrimitive(BigDecimal(value.toString()))
        type == "boolean" -> JsonPrimitive(value.toString().toBooleanStrict())
        value is Number && type != "string" -> JsonPrimitive(value)
        else -> JsonPrimitive(value.toString())
    }
}

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

/** A bound the move "time passes" can go past; [none] says why a search had no value for it. */
private enum class TimeBound(val says: String, val none: String) {
    Lease("the lease of a started write", "no write was left started when time passed"),
    Approval("the expiry of a waiting approval", "no approval waited when time passed"),
    Key("the lifetime of a key", "no write had taken effect when time passed"),
}

/** A breadth-first search over sequences of moves; see [searchMoves]. */
internal class MoveSearch<A>(
    private val plan: MovePlan<A>,
    private val depth: Int,
    private val budget: Int,
    private val paths: Int,
    valuesPerTool: Int,
    private val twoCallReplies: Int,
    private val seed: Long,
    private val replay: List<String> = emptyList(),
    private val keyLifetime: Duration? = null,
    private val mayDoNothing: Boolean = false,
    private val withoutTools: Set<String> = emptySet(),
    private val folder: KeptFolder? = null,
) {
    private val values = MoveValues(plan.seeds, valuesPerTool)
    private val tools = LinkedHashMap<String, ToolSpec>()
    private val offeredTogether = linkedSetOf<Set<String>>()

    /** The configuration documents the first runs recorded, or why there are none. */
    private var configurations: List<JsonObject>? = null
    private var unread: String? = "No run recorded a configuration."
    private var takesStops = false

    /** How often a move of the clock went past each bound, over every sequence played. */
    private val passed = mutableMapOf<TimeBound, Int>()

    /** The sentences of the stored steps that were in no form this check reads, each once. */
    private val notRead = linkedSetOf<String>()

    /** What one step of a sequence was: its [title], what was seen in it, and how many effects there were after it. */
    private class StepLog(val title: String) {
        val seen = mutableListOf<String>()
        var effects = 0
    }

    /** One sequence against one new application. */
    private inner class Played(moves: List<Move>, private val probe: Boolean = false) {
        val queue = ArrayDeque(moves)
        val steps = mutableListOf<StepLog>()
        val made = mutableListOf<MoveCall>()
        var dropped = false

        /** The move that could not happen, as a replay names it, when the sequence was dropped. */
        var stopped: String? = null

        /** The classes of what the application threw, each once. */
        val threw = linkedSetOf<String>()
        var lost = false
        private val stepOfCall = mutableMapOf<String, Int>()
        private var asked = 0
        private var ids = 0
        private var armed: MoveEvent? = null
        private var request = 1
        private val clock = SettableClock(Instant.parse("2026-01-05T09:00:00Z"))
        private val kept = mutableListOf<Any>()
        val system = CountingSystem()
        private val lastEffect = mutableMapOf<String, Instant>()
        lateinit var storage: ExecutionStore
        private lateinit var process: MoveProcess
        private var app: A? = null
        private val model = FakeModel { reply(it) }

        init {
            system.watch = object : OutsideWatch {
                private val given = mutableMapOf<String, Any?>()

                override suspend fun act(key: String, answer: String): String = outsideCall(key).let { call ->
                    (if (call.again == null) answer else system.firstAnswer(key)!!).also(call::made)
                }

                override fun outsideCall(key: String): OutsideCall {
                    val fault = armed.also { armed = null }
                    if (fault == MoveEvent.Unsent) throw IOException("The outside system could not be reached. Nothing was done.")
                    val first = system.firstAnswer(key)
                    val now = clock.instant()
                    // With a lifetime the outside system drops a repeated key until it has forgotten it; without one it takes each call.
                    val remembered = keyLifetime?.let { life -> lastEffect[key]?.let { !life.isFinite() || !now.isAfter(it.plus(life.toJavaDuration())) } } == true
                    val known = first != null && remembered
                    if (known) note("The outside system knows the key and answers as before: no new effect")
                    return object : OutsideCall {
                        override val again = if (known) OutsideCall.Again(given[key]) else null

                        override fun made(value: Any?) {
                            if (!known) {
                                system.effect(key, value.toString())
                                lastEffect[key] = now
                                given[key] = value
                            }
                            if (fault == MoveEvent.Lost) throw IOException("The connection dropped before the answer came.")
                        }
                    }
                }

                override fun find(key: String): String? = system.firstAnswer(key)
            }
        }

        private suspend fun build() {
            process = MoveProcess(model, storage, system, clock, kept)
            app = plan.app(process)
        }

        @Suppress("UNCHECKED_CAST")
        private fun theApp(): A = app as A

        suspend fun play() {
            storage = plan.createStore(clock)
            build()
            var first = probe
            while (!dropped && !lost && (first || queue.isNotEmpty())) {
                first = false
                when (val head = queue.firstOrNull()) {
                    is Move.Happens -> {
                        queue.removeFirst()
                        perform(head.event)
                    }
                    Move.EndTurn -> queue.removeFirst()
                    else -> {
                        val before = queue.size
                        answered(attempt { plan.request(process, theApp(), request) })
                        // The application never let the model make this move: it refused the request, or waits for a person.
                        if (queue.size == before && head != null) drop(head.compact())
                    }
                }
                steps.lastOrNull()?.effects = system.effects.size
            }
            // A fault that met no write changed nothing: the sequence without it says the same.
            armed?.let { drop(it.id) }
        }

        /** How many moves did something: a reply the model made, a decision that was taken, time that passed, a stop that was asked. */
        var acted = 0

        private fun drop(move: String) {
            dropped = true
            if (stopped == null) stopped = move
        }

        private suspend fun perform(event: MoveEvent) {
            begin(
                when (event) {
                    MoveEvent.Unsent -> "The next outside write will fail before its effect"
                    MoveEvent.Lost -> "The next outside write will take effect and lose its answer"
                    else -> event.says.replaceFirstChar { it.uppercase() }
                },
            )
            when (event) {
                MoveEvent.Unsent, MoveEvent.Lost -> armed = event
                MoveEvent.Approve, MoveEvent.Reject -> {
                    val before = decided()
                    val block = plan.approve
                    val no = plan.reject
                    answered(attempt { if (event == MoveEvent.Approve) block!!(process, theApp()) else no!!(process, theApp(), "Not this one.") })
                    if (decided() == before) drop(event.id) else acted++
                }
                MoveEvent.Restart -> build()
                MoveEvent.NewRequest -> request++
                MoveEvent.Stop -> stop().also { if (!dropped) acted++ }
                MoveEvent.TimePasses -> passTime().also { if (!dropped) acted++ }
            }
        }

        /** Moves the clock to just after the nearest bound that has a value; without one the move cannot happen. */
        private suspend fun passTime() {
            val now = clock.instant()
            val bounds = buildList {
                for (run in runs()) {
                    run.steps.filterIsInstance<StepRecord.Started>().forEach { step -> storedStep(step).leaseUntil?.let { add(TimeBound.Lease to it) } }
                    run.approvals.filter { it.state == ApprovalState.Pending }.forEach { add(TimeBound.Approval to it.expiresAt) }
                }
                keyLifetime?.takeIf { it.isFinite() }?.let { life -> lastEffect.values.forEach { add(TimeBound.Key to it.plus(life.toJavaDuration())) } }
            }.filter { !it.second.isBefore(now) }
            val nearest = bounds.minOfOrNull { it.second }
            if (nearest == null) {
                drop(MoveEvent.TimePasses.id)
                return
            }
            val after = nearest.plusSeconds(1)
            val over = bounds.filter { !it.second.isAfter(after) }.map { it.first }.distinct().sorted()
            clock.set(after)
            over.forEach { passed.merge(it, 1, Int::plus) }
            note("${java.time.Duration.between(now, after).toKotlinDuration()} pass: the clock is past ${over.joinToString(" and ") { it.says }}")
        }

        private suspend fun stop() {
            val stops = storage as? RunStops
            val open = runs().filter { it.run.status != RunStatus.Finished }
            if (stops == null || open.isEmpty()) {
                drop(MoveEvent.Stop.id)
                return
            }
            for (run in open) {
                try {
                    stops.requestStop(run.run.runId, by = "operator", reason = "asked to stop")
                } catch (_: KaitException) {
                    drop(MoveEvent.Stop.id)
                }
            }
        }

        private suspend fun decided(): Int = runs().sumOf { run -> run.approvals.count { it.state == ApprovalState.Approved || it.state == ApprovalState.Denied } }

        suspend fun runs(): List<StoredRun> = storage.listRuns(MAX_RUNS).mapNotNull { storage.loadRun(it.runId) }

        private suspend fun attempt(block: suspend () -> Any?): Result<Any?> = try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (thrown: Exception) {
            if (!lost) threw += nameOf(thrown)
            Result.failure(thrown)
        }

        private fun answered(result: Result<Any?>) {
            val said = result.fold(
                { if (it == null || it == Unit) null else "The application answered: ${short(it.toString())}" },
                { "The application threw ${nameOf(it)}: ${short(it.message.orEmpty())}" },
            )
            if (said != null) note(said)
        }

        private fun nameOf(thrown: Throwable): String = thrown::class.simpleName ?: thrown.javaClass.name

        private fun begin(title: String) {
            steps.lastOrNull()?.effects = system.effects.size
            steps += StepLog(title)
        }

        private fun note(text: String) {
            if (steps.isEmpty()) steps += StepLog("Before the first move")
            steps.last().seen += text
        }

        /** What the played model answers [asking]: the next move when it is the model's and the asking agent offers its tools. */
        private suspend fun reply(asking: ModelRequest): ModelResponse {
            if (++asked > MAX_MODEL_CALLS) {
                lost = true
                throw IllegalStateException("searchMoves stopped a sequence in which the model was asked more than $MAX_MODEL_CALLS times.")
            }
            asking.tools.forEach { tools.putIfAbsent(it.name, it) }
            if (asking.tools.isNotEmpty()) offeredTogether += asking.tools.map { it.name }.toSet()
            for (output in asking.messages.filterIsInstance<Message.ToolOutput>()) {
                val step = stepOfCall.remove(output.toolCallId) ?: continue
                steps[step].seen += "${output.toolName ?: "The tool"} answered${if (output.isError) " with an error" else ""}: ${short(output.text)}"
            }
            while (true) {
                when (val move = queue.firstOrNull()) {
                    null -> return text(asking)
                    Move.EndTurn -> {
                        queue.removeFirst()
                        begin("The model ends its turn")
                        return text(asking)
                    }
                    is Move.Happens -> when (move.event) {
                        MoveEvent.Unsent, MoveEvent.Lost, MoveEvent.Stop -> {
                            queue.removeFirst()
                            perform(move.event)
                            if (dropped) return text(asking)
                        }
                        else -> return text(asking)
                    }
                    is Move.Reply -> {
                        if (move.calls.any { call -> asking.tools.none { it.name == call.tool } }) return text(asking)
                        queue.removeFirst()
                        begin(move.toString().replaceFirstChar { it.uppercase() })
                        made += move.calls
                        acted++
                        val calls = move.calls.map { call -> ToolCall("call-${++ids}", call.tool, call.arguments).also { stepOfCall[it.id] = steps.lastIndex } }
                        return ModelResponse(Message.Assistant("", calls), null, FinishReason.ToolCalls)
                    }
                }
            }
        }

        private fun text(asking: ModelRequest): ModelResponse =
            ModelResponse(Message.Assistant(asking.responseSchema?.let { values.sample(it).toString() } ?: "Done."))

        /** What a rule looks at: the application built anew, and the writes as the store and the outside system have them. */
        suspend fun outcome(): MoveOutcome<A> {
            armed = null
            build()
            val writes = writes()
            val held = system.effects.map { key -> writes.firstOrNull { it.key == key } ?: MoveWrite("", JsonObject(emptyMap()), key, ToolCallOutcome.Unknown, system.effects.count { it == key }, null, "") }
            return MoveOutcome(theApp(), held, writes)
        }

        private suspend fun writes(): List<MoveWrite> {
            val effects = system.effects
            return runs().flatMap { run ->
                run.steps.mapNotNull { step ->
                    val stored = storedStep(step)
                    if (stored is StoredStep.NotRead) notRead += stored.why
                    val write = stored as? StoredStep.ToolWrite ?: return@mapNotNull null
                    val tool = write.tool
                    val key = write.key ?: return@mapNotNull null
                    val hash = write.argumentsHash
                    val approval = run.approvals.lastOrNull { it.binding.step == step.step && it.state == ApprovalState.Approved }
                    MoveWrite(
                        tool,
                        approval?.editedArguments ?: made.firstOrNull { it.tool == tool && canonicalArgumentsHash(it.arguments) == hash }?.arguments ?: JsonObject(emptyMap()),
                        key,
                        when (step) {
                            is StepRecord.Completed -> ToolCallOutcome.Completed
                            is StepRecord.Failed -> ToolCallOutcome.Failed
                            else -> ToolCallOutcome.Unknown
                        },
                        effects.count { it == key },
                        approval?.decidedBy,
                        run.run.runId,
                    )
                }
            }
        }

        /** The configuration documents of the runs so far, and whether the store takes a request to stop. */
        suspend fun readConfiguration() {
            takesStops = storage is RunStops
            val records = storage as? RunRecords
            if (records == null) {
                unread = "The store ${storage::class.simpleName ?: "custom"} keeps no run records (RunRecords), so no run recorded its configuration."
                return
            }
            val documents = configurations.orEmpty().toMutableList()
            try {
                for (run in storage.listRuns(MAX_RUNS)) records.runConfigurations(run.runId).filterNotNull().forEach { if (it !in documents) documents += it }
            } catch (failed: KaitException) {
                unread = "The configuration of a run could not be read: ${failed.message}"
                return
            }
            if (documents.isNotEmpty()) {
                configurations = documents
                unread = null
            }
        }
    }

    /** The tools the manifests say write; null when no manifest was read, and every tool is then taken to write. */
    private fun writing(): Set<String>? = configurations?.flatMap { toolsOf(it) }?.filter { (it["writes"] as? JsonPrimitive)?.booleanOrNull == true }?.mapNotNull { it.text("name") }?.toSet()

    private fun handingOver(): Set<String> = configurations.orEmpty().flatMap { toolsOf(it) }.filter { "delegatesTo" in it }.mapNotNull { it.text("name") }.toSet()

    private fun toolsOf(configuration: JsonObject): List<JsonObject> = (configuration["tools"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

    /** Learns the tools: one request without a move, then one call of each tool that hands work to another agent. */
    private suspend fun discover() {
        val first = Played(emptyList(), probe = true)
        first.play()
        first.readConfiguration()
        require(tools.isNotEmpty()) {
            "searchMoves: no request with a tool reached the model when request { } ran" +
                first.steps.flatMap { it.seen }.lastOrNull()?.let { " ($it)" }.orEmpty() +
                ". Give `model` of the app block to the agent, and let request { } start a turn."
        }
        val probed = mutableSetOf<String>()
        repeat(MAX_AGENT_DEPTH) {
            for (name in handingOver() - probed - withoutTools) {
                probed += name
                val call = values.callsOf(tools.getValue(name)).firstOrNull() ?: continue
                Played(listOf(Move.Reply(listOf(call))), probe = true).also { it.play() }.readConfiguration()
            }
        }
        val unknown = withoutTools - tools.keys
        require(unknown.isEmpty()) {
            "searchMoves: withoutTools names ${unknown.joinToString()}, and no agent the search reached offers that. Offered were: ${tools.keys.joinToString()}."
        }
        require(withoutTools.size < tools.size) { "searchMoves: withoutTools leaves out every tool (${tools.keys.joinToString()}), so there is no call to try. Leave one in." }
    }

    private class Alphabet(val moves: List<Move>, val singles: Int, val pairs: Int, val allPairs: Int, val events: List<MoveEvent>, val notTried: List<String>)

    private fun alphabet(): Alphabet {
        val writing = writing()
        val handingOver = handingOver()
        val singles = tools.values.filter { it.name !in withoutTools }.flatMap { values.callsOf(it) }
        val writes = singles.filter { (writing == null || it.tool in writing) && it.tool !in handingOver }
        val same = writes.map { Move.Reply(listOf(it, it)) }
        val mixed = writes.flatMapIndexed { index, one ->
            writes.drop(index + 1).filter { other -> offeredTogether.any { one.tool in it && other.tool in it } }.map { Move.Reply(listOf(one, it)) }
        }.shuffled(Random(seed))
        val pairs = (same + mixed).take(twoCallReplies)
        val notTried = mutableListOf<String>()
        val events = MoveEvent.entries.filter { event ->
            val why = when {
                plan.rules.all { event in it.without } -> "every rule is without it"
                event == MoveEvent.Approve && plan.approve == null -> "the scenario has no approve { }"
                event == MoveEvent.Reject && plan.reject == null -> "the scenario has no reject { }"
                event == MoveEvent.Stop && !takesStops -> "the store takes no request to stop"
                else -> null
            }
            if (why != null) notTried += "${event.id} ($why)"
            why == null
        }
        val moves = singles.map { Move.Reply(listOf(it)) } + Move.EndTurn + events.map { Move.Happens(it) } + pairs
        return Alphabet(moves, singles.size, pairs.size, same.size + mixed.size, events, notTried)
    }

    private fun isArm(move: Move?): Boolean = move is Move.Happens && (move.event == MoveEvent.Unsent || move.event == MoveEvent.Lost)

    /** Whether [move] can come after [before] without saying the same as a shorter or another sequence. */
    private fun follows(before: Move?, move: Move): Boolean {
        if (before == Move.EndTurn && move !is Move.Reply) return false
        if (isArm(before)) return move is Move.Reply || move == Move.Happens(MoveEvent.Approve)
        return when (move) {
            is Move.Reply -> true
            Move.EndTurn -> before is Move.Reply
            is Move.Happens -> when (move.event) {
                MoveEvent.Unsent, MoveEvent.Lost -> true
                // Time can pass twice: the second move goes past the next bound.
                MoveEvent.TimePasses -> before != null
                else -> before != null && before != move
            }
        }
    }

    /** A sequence is played when its last move can change what a rule sees; one that ends otherwise is only gone on from. */
    private fun ends(move: Move): Boolean = move is Move.Reply || move == Move.Happens(MoveEvent.Approve) || move == Move.Happens(MoveEvent.Reject)

    private fun eventsOf(sequence: List<Move>): Set<MoveEvent> = sequence.mapNotNull { (it as? Move.Happens)?.event }.toSet()

    private fun shape(sequence: List<Move>): List<Any> = sequence.map { move -> if (move is Move.Reply) move.calls.map { it.tool } else move }

    /** Whether [long] has the moves of [short] in it, in order. */
    private fun holds(long: List<Move>, short: List<Move>): Boolean {
        var at = 0
        for (move in long) {
            val wanted = short.getOrNull(at) ?: break
            if (move == wanted || move is Move.Reply && wanted is Move.Reply && move.calls.containsAll(wanted.calls)) at++
        }
        return at == short.size
    }

    private class Level(val length: Int, var played: Int = 0, var all: Int = 0)

    /** A replayed sequence that broke no rule: its [text], what happened, and the first move that could not happen, if one. */
    private class Kept(val text: String, val steps: List<String>, val stoppedAt: String?, val nothing: Boolean = false)

    /** Why a replayed sequence cannot be played against the application of today. */
    private class Misfit(val why: String) : Exception(why)

    /** What one named sequence came to: [found] when it broke a rule, else [kept]; [refused] when it says nothing any more. */
    private class PlayedAgain(val found: FoundPath? = null, val kept: Kept? = null, val refused: String? = null)

    /** Plays the sequence [text], which [named] says where it comes from; [todo] is what to do when it no longer fits. */
    private suspend fun playAgain(text: String, alphabet: Alphabet, named: String, todo: String): PlayedAgain = try {
        val sequence = parse(text, alphabet)
        val events = eventsOf(sequence)
        val rules = plan.rules.filter { rule -> events.none { it in rule.without } }
        if (rules.isEmpty()) throw Misfit("no rule is checked in a sequence with ${events.joinToString(" and ") { it.id }}: every rule is without one of them")
        val one = Played(sequence)
        one.play()
        if (one.lost) throw Misfit("the model was asked more than $MAX_MODEL_CALLS times, so it did not come to an end")
        val outcome = one.outcome()
        val failed = rules.firstOrNull { !it.holds(outcome) }
        when {
            failed != null -> PlayedAgain(FoundPath(failed.says, sequence.map { it.toString() }, sequence.sumOf { it.cost }, stepsOf(one, outcome), text))
            one.acted == 0 && !mayDoNothing -> PlayedAgain(
                refused = "searchMoves: $named checked nothing: none of its moves could happen. Its move " +
                    "${one.stopped ?: sequence.first().compact()} was the first that the application did not let happen, and no call of the " +
                    "model, no decision and no passing of time came after it. A replay in which nothing happens passes for no reason. If " +
                    "the application is meant to let none of these moves happen, pass mayDoNothing = true; else see why request { } no " +
                    "longer reaches the model.\n" + stepsOf(one, outcome).joinToString("\n"),
            )
            else -> PlayedAgain(kept = Kept(text, stepsOf(one, outcome), one.stopped, nothing = one.acted == 0))
        }
    } catch (misfit: Misfit) {
        PlayedAgain(refused = "searchMoves: $named does not fit the application any more: ${misfit.why}. The application, the seeds or the scenario changed $todo")
    }

    /** What the report says of the kept sequences once all of them held. */
    private val playedFirst = mutableListOf<String>()

    /** Plays the [kept] sequences, which come before everything else; the report when one of them fails the test, else null. */
    private suspend fun keptFirst(kept: List<KeptHistory>, alphabet: Alphabet): MoveReport? {
        val found = mutableListOf<FoundPath>()
        for ((index, one) in kept.withIndex()) {
            val again = playAgain(
                one.replay, alphabet, "the kept sequence \"${one.replay}\" of ${one.file}",
                "since it was kept. If that was on purpose, delete the file; the review sees that. If not, look for what took the move away. " +
                    "If another test keeps its files in ${folder!!.dir}, pass a folder of its own to each.",
            )
            again.refused?.let { return MoveReport(it, emptyList(), index + 1, alphabet.moves.size, failed = true) }
            again.found?.let { found += it }
            again.kept?.stoppedAt?.let { playedFirst += "  In ${one.file} the move $it could not happen; the rules were checked on what had happened." }
        }
        if (kept.isNotEmpty()) playedFirst.add(0, "Played first, from ${folder!!.historiesDir}: ${count(kept.size, "kept sequence")}, and none breaks a rule any more: ${kept.joinToString("; ") { "${it.file.fileName} (${it.replay})" }}.")
        if (found.isEmpty()) return null
        val text = buildString {
            appendFound(found)
            notEstablishedLines(configurations, unread, keyLifetime).forEach { appendLine(it) }
            appendRules()
            appendLine("Played first: ${count(kept.size, "kept sequence")}, of which ${found.size} ${if (found.size == 1) "breaks" else "break"} a rule. Nothing was searched after that.")
        }.trimEnd()
        return MoveReport(text, found, kept.size, alphabet.moves.size, failed = true)
    }

    /** Plays the sequences of [replay] and nothing else. */
    private suspend fun replayed(alphabet: Alphabet): MoveReport {
        val found = mutableListOf<FoundPath>()
        val kept = mutableListOf<Kept>()
        for (text in replay) {
            val again = playAgain(
                text, alphabet, "the replayed sequence \"$text\"",
                "since the report. Take the sequence out of replay, or search again without replay for the one of today.",
            )
            again.refused?.let { return MoveReport(it, emptyList(), found.size + kept.size + 1, alphabet.moves.size, failed = true) }
            again.found?.let { found += it }
            again.kept?.let { kept += it }
        }
        val text = buildString {
            val rows = notEstablishedLines(configurations, unread, keyLifetime)
            for (one in kept.filter { it.nothing }) {
                appendLine("searchMoves: nothing happened in the replayed sequence \"${one.text}\": none of its moves could happen, so no rule had anything to look at. The test allows that (mayDoNothing = true).")
            }
            if (found.isEmpty() && kept.none { it.nothing }) {
                appendLine("Only ${if (kept.size == 1) "the sequence" else "the ${kept.size} sequences"} of replay ${if (kept.size == 1) "was" else "were"} played. Other orders of calls: searchMoves without replay.")
            }
            if (found.isEmpty()) rows.forEach { appendLine(it) }
            appendFound(found)
            if (found.isNotEmpty()) rows.forEach { appendLine(it) }
            for (one in kept) {
                appendLine("searchMoves: the replayed sequence \"${one.text}\" breaks no rule:")
                one.steps.forEach { appendLine(it) }
                if (one.stoppedAt != null) {
                    appendLine(
                        "     Its move ${one.stoppedAt} could not happen: the application did not let the model make it, or the event had " +
                            "nothing to act on. The sequence ended there, and the rules were checked on what had happened.",
                    )
                }
            }
            appendRules()
            if (replay.any { MoveEvent.TimePasses.id in splitOutside(it, '>') }) appendTime()
            appendLine("Replayed: ${count(replay.size, "sequence")}. Nothing else was searched, so this says nothing about any other sequence.")
            playedFirst.forEach { appendLine(it) }
        }.trimEnd()
        return MoveReport(text, found, replay.size, alphabet.moves.size, failed = found.isNotEmpty(), covered(alphabet, replay.size, "only the sequences of replay were played"))
    }

    /** The moves that [text] names, each one a move of the application of today. */
    private fun parse(text: String, alphabet: Alphabet): List<Move> {
        val calls = tools.values.flatMap { values.allCallsOf(it) }.associateBy { it.compact() }
        val parts = splitOutside(text, '>')
        if (text.isBlank()) throw Misfit("it is empty")
        return parts.mapIndexed { index, part ->
            val event = MoveEvent.entries.firstOrNull { it.id == part }
            when {
                part == Move.END_TURN -> Move.EndTurn
                event != null -> {
                    alphabet.notTried.firstOrNull { it.startsWith("${event.id} (") }?.let { throw Misfit("its move ${index + 1}, $it, cannot happen") }
                    Move.Happens(event)
                }
                else -> Move.Reply(
                    splitOutside(part, '+').map { call ->
                        calls[call] ?: throw Misfit("its move ${index + 1}, $call, is ${noCall(call)}")
                    },
                )
            }
        }
    }

    private fun noCall(call: String): String {
        val name = call.substringBefore('(')
        val tool = tools[name] ?: return "a call of a tool the application does not offer; it offers ${tools.keys.joinToString()}"
        val given = values.allCallsOf(tool).map { it.compact() }
        return "no call the seeds give for \"$name\"; they give ${given.take(MAX_NAMED).joinToString("; ")}" + if (given.size > MAX_NAMED) " and ${given.size - MAX_NAMED} more" else ""
    }

    suspend fun run(): MoveReport {
        discover()
        val alphabet = alphabet()
        val kept = folder?.histories().orEmpty().distinctBy { it.replay }
        keptFirst(kept, alphabet)?.let { return it }
        if (replay.isNotEmpty()) return replayed(alphabet)
        val byCost = alphabet.moves.groupBy { it.cost }.toSortedMap()
        val alive = mutableListOf<List<List<Move>>>(listOf(emptyList()))
        val found = mutableListOf<FoundPath>()
        val broken = mutableListOf<Pair<String, List<Move>>>()
        val levels = mutableListOf<Level>()
        var played = 0
        var dropped = 0
        val threw = mutableListOf<Set<String>>()
        var lost = 0
        var held = 0
        var wrote = 0
        search@ for (length in 1..depth) {
            val level = Level(length).also { levels += it }
            val next = mutableListOf<List<Move>>()
            for ((cost, moves) in byCost) {
                if (cost > length) break
                for (prefix in alive[length - cost]) {
                    for (move in moves) {
                        if (!follows(prefix.lastOrNull(), move)) continue
                        val sequence = prefix + move
                        val events = eventsOf(sequence)
                        val rules = plan.rules.filter { rule -> events.none { it in rule.without } }
                        if (rules.isEmpty()) continue
                        if (!ends(move)) {
                            next += sequence
                            continue
                        }
                        level.all++
                        if (played >= budget) continue
                        played++
                        level.played++
                        val one = Played(sequence)
                        one.play()
                        if (one.threw.isNotEmpty()) threw += one.threw
                        if (one.lost) lost++
                        if (one.dropped) dropped++
                        if (one.dropped || one.lost) continue
                        val outcome = one.outcome()
                        held = maxOf(held, outcome.held.size)
                        wrote = maxOf(wrote, outcome.writes.size)
                        val failed = rules.firstOrNull { !it.holds(outcome) }
                        if (failed == null) {
                            next += sequence
                            continue
                        }
                        val known = broken.any { (rule, earlier) -> rule == failed.says && (holds(sequence, earlier) || shape(sequence) == shape(earlier)) }
                        broken += failed.says to sequence
                        if (!known) {
                            found += FoundPath(failed.says, sequence.map { it.toString() }, sequence.sumOf { it.cost }, stepsOf(one, outcome), sequence.joinToString(Move.THEN) { it.compact() })
                            if (found.size >= paths) break@search
                        }
                    }
                }
            }
            alive += next
            if (played >= budget) break
        }
        // A rule reads what the outside system holds and the writes the store has; with neither in any sequence it read nothing.
        val nothing = found.isEmpty() && held == 0 && wrote == 0
        val text = report(alphabet, found, levels, played, dropped, threw, lost, held, nothing) +
            playedFirst.joinToString("") { "\n$it" }
        return MoveReport(text, found, played, alphabet.moves.size, failed = found.isNotEmpty() || nothing && !mayDoNothing, covered(alphabet, played, null))
    }

    /** What the search covered, for the promises; [nothing] says why it was no search. */
    private fun covered(alphabet: Alphabet, played: Int, nothing: String?): Searched = Searched(
        configurations, unread, plan.rules.map { it.says }, alphabet.events.map { it.id }, played, seed, NEVER_TRIED, nothing,
        except = plan.rules.associate { rule -> rule.says to rule.without.map { it.id }.toSet() },
    )

    private fun stepsOf(played: Played, outcome: MoveOutcome<A>): List<String> = buildList {
        played.steps.forEachIndexed { index, step ->
            add("  ${index + 1}. ${step.title}.")
            step.seen.forEach { add("       $it") }
            val holds = outcome.held.take(step.effects)
            add("       The outside system holds: " + if (holds.isEmpty()) "nothing." else holds.joinToString("; ") { if (it.tool.isEmpty()) "an effect under key ${it.key}" else "${it.tool} ${it.arguments}" } + ".")
        }
        val open = outcome.writes.filter { it.outcome != ToolCallOutcome.Completed || it.effects != 1 || it.approvedBy != null }
        if (open.isNotEmpty()) {
            add("     The store has: " + open.joinToString("; ") { "${it.tool} ${it.arguments} ${it.outcome.name.lowercase()}, ${it.effects} ${if (it.effects == 1) "effect" else "effects"}${it.approvedBy?.let { by -> ", approved by $by" }.orEmpty()}" } + ".")
        }
    }

    private fun report(alphabet: Alphabet, found: List<FoundPath>, levels: List<Level>, played: Int, dropped: Int, threw: List<Set<String>>, lost: Int, held: Int, nothing: Boolean): String = buildString {
        val rows = notEstablishedLines(configurations, unread, keyLifetime)
        val ended = found.size >= paths
        if (nothing) {
            val what = "in none of the ${count(played, "sequence")} it played did a write take effect in the outside system, and none left a write of a tool in the store"
            if (mayDoNothing) {
                appendLine("searchMoves: nothing happened: $what, so no rule had anything to look at. The test allows that (mayDoNothing = true).")
            } else {
                appendLine(
                    "searchMoves checked nothing: $what, so no rule had anything to look at. A search in which nothing happens passes for no " +
                        "reason. Let the write tools call system.act(key) with the key the handler got, give `store` to the agents as their " +
                        "executionStore, and add approve { } when every write waits for a person. If the application is meant to let nothing " +
                        "happen, pass mayDoNothing = true. What was tried:",
                )
            }
        }
        if (found.isEmpty() && !nothing) {
            appendLine("The model asked in other orders than one script: ${count(played, "sequence")} of up to ${count(levels.last().length, "move")}. $EVERY_POINT")
        }
        if (found.isEmpty()) rows.forEach { appendLine(it) }
        if (found.isEmpty() && !nothing) {
            appendLine(
                "searchMoves: no sequence found that breaks a rule, in ${count(played, "sequence")} of up to ${levels.last().length} " +
                    "${if (levels.last().length == 1) "move" else "moves"}. That is no evidence about a longer sequence, another value or a move that was not tried.",
            )
        }
        appendFound(found)
        if (found.isNotEmpty()) rows.forEach { appendLine(it) }
        appendRules()
        appendLine("Moves of the model, ${alphabet.singles + alphabet.pairs + 1}:")
        alphabet.moves.filterIsInstance<Move.Reply>().filter { it.calls.size == 1 }.forEach { appendLine("  - ${it.calls[0]}") }
        appendLine("  - ${alphabet.pairs} of ${alphabet.allPairs} replies with two calls" + if (alphabet.pairs < alphabet.allPairs) " (twoCallReplies)" else "")
        appendLine("  - the model ends its turn, and its next call is in a new turn")
        values.notes.forEach { appendLine("  - $it") }
        if (withoutTools.isNotEmpty()) {
            val writing = writing().orEmpty()
            appendLine("  - not called: ${withoutTools.joinToString("; ") { if (it in writing) "$it, which writes" else it }} (withoutTools)")
        }
        appendLine("Outside events, ${alphabet.events.size} of ${MoveEvent.entries.size}:")
        alphabet.events.forEach { appendLine("  - ${it.id}: ${it.says}") }
        if (alphabet.notTried.isNotEmpty()) appendLine("  - not tried: ${alphabet.notTried.joinToString("; ")}")
        if (MoveEvent.TimePasses in alphabet.events) appendTime()
        appendLine(
            "Sequences played, shortest first: " +
                levels.joinToString("; ") { level ->
                    // The search left the last length when it had its paths, so how many there are of it was not counted.
                    val of = if (ended && level === levels.last()) "" else " of ${level.all}"
                    "${level.played}$of with ${count(level.length, "move")}"
                } + "." +
                (if (ended) " The search ended at the ${if (paths == 1) "first" else "last"} sequence printed." else "") +
                (if (played >= budget && !ended) " The budget of $budget ended the search." else ""),
        )
        appendLine(
            "Of these, ${count(dropped, "sequence")} had a move that could not happen and went no further" +
                (if (threw.isNotEmpty()) "; in ${threw.size} the application threw: ${classesIn(threw)}" else "") +
                (if (lost > 0) "; $lost were stopped because the model was asked more than $MAX_MODEL_CALLS times" else "") + ".",
        )
        if (held == 0 && found.isEmpty() && !nothing) appendLine("No sequence made an effect in the outside system: the store has writes of a tool, and none took effect. Let the write tools call system.act(key).")
        if (notRead.isNotEmpty()) {
            appendLine("Stored steps no rule saw:")
            notRead.take(MAX_NOT_READ).forEach { appendLine("  - $it") }
            if (notRead.size > MAX_NOT_READ) appendLine("  - and ${notRead.size - MAX_NOT_READ} more")
        }
        appendLine("Never tried:")
        NEVER_TRIED.forEach { appendLine("  - $it") }
    }.trimEnd()

    /** The classes thrown, each with the number of sequences it was thrown in; one sequence can have thrown more than one. */
    private fun classesIn(threw: List<Set<String>>): String {
        val classes = threw.flatten().groupingBy { it }.eachCount().entries.sortedWith(compareBy({ -it.value }, { it.key }))
        return classes.take(MAX_CLASSES).joinToString { "${it.key} in ${it.value}" } + if (classes.size > MAX_CLASSES) ", and ${classes.size - MAX_CLASSES} more" else ""
    }

    /** The sequences that broke a rule, each with what to pass to play it alone; the same lines in a search and in a replay. */
    private fun StringBuilder.appendFound(found: List<FoundPath>) {
        found.forEachIndexed { index, path ->
            appendLine(
                "searchMoves: a sequence of ${count(path.length, "move")} breaks the rule \"${path.rule}\"" +
                    (if (found.size > 1) " (${index + 1} of ${found.size}, shortest first)" else "") + ":",
            )
            path.steps.forEach { appendLine(it) }
            appendLine(
                "     " + (
                    folder?.keep(path.rule, path.replay, path.steps)?.says
                        ?: "Keep it as a test: add  replay = listOf(\"${kotlinText(path.replay)}\")  to searchMoves(...). It then plays this sequence and nothing else."
                    ),
            )
        }
        if (found.isNotEmpty()) {
            appendLine(
                "A rule is your reading of the policy: the search cannot tell a gap from a policy. If the application is meant to " +
                    "allow this sequence, the rule asks for more than the policy does.",
            )
        }
        if (found.isNotEmpty()) folder?.changedSettings(configurations)?.forEach { appendLine(it) }
    }

    /** Which bounds a move of the clock went past, and which it had no value for and why. */
    private fun StringBuilder.appendTime() {
        appendLine("Time passes moved the clock to just after the nearest of three bounds:")
        for (bound in TimeBound.entries) {
            val times = passed[bound]
            val none = when {
                bound != TimeBound.Key -> bound.none
                keyLifetime == null -> "keyLifetime was not passed; the outside system then takes a repeated key as a new write"
                !keyLifetime.isFinite() -> "keyLifetime is infinite: the outside system never forgets a key"
                else -> bound.none
            }
            appendLine("  - ${bound.says}: " + if (times != null) count(times, "time") else "no value, because $none")
        }
    }

    private fun StringBuilder.appendRules() {
        appendLine("Rules:")
        for (rule in plan.rules) {
            appendLine("  - \"${rule.says}\"" + if (rule.without.isEmpty()) "" else ", not checked in a sequence with ${rule.without.joinToString { it.id }}")
        }
    }

    private fun count(number: Int, word: String): String = "$number $word${if (number == 1) "" else "s"}"

    companion object {
        const val MAX_MODEL_CALLS = 200
        const val EVERY_POINT = "A stop at each stored change, and an answer that comes late: verifyWrites."
        const val MAX_RUNS = 1000
        const val MAX_NOT_READ = 5
        const val MAX_NAMED = 6
        const val MAX_CLASSES = 5
        const val MAX_AGENT_DEPTH = 4

        val NEVER_TRIED = listOf(
            "a sequence longer than the depth, and the sequences the budget left out",
            "values other than the seeds, their halves and the number just under them",
            "three or more calls in one reply, and calls of two agents in one reply",
            "time other than the three bounds: a deadline of the application's own, a timeout, a clock that goes back",
            "a failure of the store (verifyWrites tries that)",
            "two requests at the same time (verifyWrites does not try them either)",
            "what the model says: a rule sees writes and the outside system, never text",
        )

        /** [text] as it stands between the quotes of a Kotlin string. */
        fun kotlinText(text: String): String = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")

        /** The parts of [text] between [mark]s that stand outside quotes and brackets, trimmed. */
        fun splitOutside(text: String, mark: Char): List<String> {
            val parts = mutableListOf<String>()
            val part = StringBuilder()
            var depth = 0
            var quoted = false
            var escaped = false
            for (c in text) {
                when {
                    escaped -> escaped = false
                    quoted && c == '\\' -> escaped = true
                    c == '"' -> quoted = !quoted
                    quoted -> Unit
                    c == '(' || c == '[' || c == '{' -> depth++
                    c == ')' || c == ']' || c == '}' -> depth--
                }
                if (c == mark && !quoted && depth == 0) {
                    parts += part.toString().trim()
                    part.clear()
                } else {
                    part.append(c)
                }
            }
            return parts + part.toString().trim()
        }

        fun short(text: String): String = text.replace('\n', ' ').let { if (it.length <= 240) it else it.take(237) + "..." }
    }
}
