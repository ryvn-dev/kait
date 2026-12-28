package dev.ryvn.kait.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** What became of an assurance that Kait gives elsewhere; [word] is how the manifest says it. */
internal enum class Standing(val word: String) {
    /** Somebody else answers for it. */
    TakenOver("takenOver"),

    /** It holds in part. */
    Weaker("weaker"),

    /** It may hold, and nothing here can tell. */
    CannotBeVerified("cannotBeVerified"),

    /** It does not hold. */
    Lost("lost"),
}

/**
 * One thing this configuration leaves open. [where] names the tools, middleware or store it is about, none for the whole
 * agent, and returns null when the configuration does not have it; [says] is the sentence a person reads; [faults] are the
 * faults of `verifyWrites` that can show it, by their names there.
 */
internal class OpenPoint(
    val id: String,
    val standing: Standing,
    val says: String,
    val faults: List<String> = emptyList(),
    val where: (DeclaredAgent) -> List<String>?,
)

/** The parts of a [manifest] that the conditions read: names and flags, for there is no code in it. */
internal class DeclaredAgent(manifest: JsonObject) {
    class DeclaredTool(entry: JsonObject) {
        val name: String = entry.text("name")!!
        val writes: Boolean = entry.text("writes") == "true"
        val hasKey: Boolean = entry.text("idempotencyKey") == "true"
        val saysKeyLifetime: Boolean = entry.text("keyLifetimeSeconds") != null
        val origin: String? = entry.text("origin")
        val approval: JsonObject? = entry["approval"]?.jsonObject
        val delegates: Boolean = "delegatesTo" in entry
    }

    private val declared = manifest.getValue("tools").jsonArray.map { DeclaredTool(it.jsonObject) }

    /** The tools that hand work to a child agent. They do nothing themselves: the child's manifest speaks for that work. */
    val delegations: List<DeclaredTool> = declared.filter { it.delegates }
    val tools: List<DeclaredTool> = declared.filterNot { it.delegates }
    val writes: List<DeclaredTool> = tools.filter { it.writes }

    private val hooks = manifest.getValue("middleware").jsonArray.map { it.jsonObject }.filter { it.text("origin") != "kait" }
    val ownMiddleware: List<String> = hooks.map { it.text("name")!! }

    /** The middleware that may answer a tool call: Kait's own does not, and a hook of the builder's block says what it hooks. */
    val answering: List<String> = hooks.filter { it.text("origin") != "hook" || it.text("name")!!.substringBefore('#') == "wrapToolCall" }
        .map { it.text("name")!! }.takeIf { tools.isNotEmpty() }.orEmpty()

    val hasBudget: Boolean = manifest.getValue("limits").jsonObject.getValue("declared").jsonArray
        .any { it.jsonObject.text("name")!!.startsWith("budget") }

    private val stores = manifest.getValue("stores").jsonObject
    val executionStore: String? = stores.text("execution")
    val hasLeases: Boolean = stores.text("leases") == "true"
    val hasRecords: Boolean = stores.text("records") == "true"
    val conversationStore: String? = stores.text("conversation")
    val lastWriterWins: Boolean = stores.text("conversationVersions") == "lastWriterWins"
}

private fun JsonObject.text(key: String): String? = get(key)?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull

private fun List<DeclaredAgent.DeclaredTool>.names(): List<String>? = map { it.name }.ifEmpty { null }

/** Every point this version knows, in the order the manifest shows them: what can happen to a write first. */
internal val openPoints: List<OpenPoint> = listOf(
    OpenPoint(
        "write-end-needs-a-person", Standing.CannotBeVerified,
        "When one of these writes is cut off, nothing here can tell whether it took effect. It stays recorded as started and is " +
            "not made again until your code records how it ended, with reconcileCompleted or reconcileFailed.",
        listOf("lost", "late", "stop-in-flight"),
    ) { agent -> agent.writes.names().takeIf { agent.executionStore != null } },
    OpenPoint(
        "no-store", Standing.Lost,
        "The agent has no execution store, so nothing keeps that one of these writes began: after the process stopped, no resume " +
            "and no person finds the write that was open. Set executionStore and run turns with start.",
        listOf("stop-in-flight"),
    ) { agent -> agent.writes.names().takeIf { agent.executionStore == null } },
    OpenPoint(
        "new-write-each-time", Standing.Lost,
        "Every call of these tools is a new write (WriteRepeat.NewWrite), so a request that arrives twice, or a call the model " +
            "makes twice, is carried out twice. Pass an idempotencyKey that is the same for the same request.",
        listOf("again", "asked-again"),
    ) { agent -> agent.writes.filter { !it.hasKey }.names() },
    OpenPoint(
        "key-lifetime", Standing.CannotBeVerified,
        "A repeat of these writes has no second effect only while the outside system remembers the idempotency key. How long it " +
            "does is not declared here; after that time the same key takes effect again.",
        listOf("key-over", "again-later"),
    ) { agent -> agent.writes.filter { it.hasKey && !it.saysKeyLifetime }.names() },
    OpenPoint(
        "approval-condition", Standing.Weaker,
        "The rule that decides whether a person is asked sees one call at a time, so an amount that is split over several calls " +
            "can stay under it. The requireApproval with because also counts the earlier calls of the turn.",
    ) { agent -> agent.tools.filter { it.approval?.text("conditional") == "true" && it.approval.text("counts") == "call" }.names() },
    OpenPoint(
        "recorded-results-are-readable", Standing.TakenOver,
        "The results of approved calls stay in the execution store. A call for another principal does not get them, but loadRun " +
            "and the tables of the store give them to any code that reads there: your application decides which code may.",
    ) { agent -> agent.tools.filter { it.approval != null }.names() },
    OpenPoint(
        "no-leases", Standing.Lost,
        "This execution store has no run leases (RunLeases), so a worker that was taken for dead can still work on a run that " +
            "another worker goes on with, and both can make the same write.",
    ) { agent -> agent.executionStore?.takeIf { !agent.hasLeases }?.let(::listOf) },
    OpenPoint(
        "no-records", Standing.Lost,
        "This execution store keeps no run records (RunRecords): runRecord and runConfigurations have nothing to show, and after " +
            "a failure only the stored steps say what happened.",
    ) { agent -> agent.executionStore?.takeIf { !agent.hasRecords }?.let(::listOf) },
    OpenPoint(
        "conversation-two-instances", Standing.Lost,
        "In this conversation store the last writer wins: when two processes answer in one conversation at the same time, the " +
            "later save drops the messages of the other.",
    ) { agent -> agent.conversationStore?.takeIf { agent.lastWriterWins }?.let(::listOf) },
    OpenPoint(
        "model-path-unmanaged", Standing.CannotBeVerified,
        "The budget counts the model calls that Kait makes. If one of these calls a model with a client of its own, that call is " +
            "not counted, and nothing here can tell that it does.",
    ) { agent -> (agent.tools.map { it.name } + agent.ownMiddleware).takeIf { agent.hasBudget && it.isNotEmpty() } },
    OpenPoint(
        "mcp-server-executes", Standing.TakenOver,
        "An MCP server carries out these calls. Kait checks and records each call; what happens once it is sent is up to the server.",
    ) { agent -> agent.from("mcp").names() },
    OpenPoint(
        "mcp-key-in-meta", Standing.Weaker,
        "The idempotency key of these writes travels in the _meta of the request. Only a server that reads it there can drop a " +
            "repeated write.",
        listOf("lost", "again"),
    ) { agent -> agent.from("mcp").filter { it.writes }.names() },
    OpenPoint(
        "mcp-effect-unseen", Standing.CannotBeVerified,
        "What the server did is known from its answer alone. That a tool of it only reads is what the server says.",
    ) { agent -> agent.from("mcp").names() },
    OpenPoint(
        "mcp-content-dropped", Standing.Lost,
        "The arguments of these tools have no Kotlin type, and the model reads of an answer only the text: images and other " +
            "content are left out.",
    ) { agent -> agent.from("mcp").names() },
    OpenPoint(
        "external-retries", Standing.TakenOver,
        "The code behind these tools has its own retries and time limits. Kait sees one call, however often that code sends it.",
    ) { agent -> agent.from("external").names() },
    OpenPoint(
        "external-exceptions", Standing.Weaker,
        "An exception of the code behind these writes leaves the outcome unknown, a plain refusal too, unless the adapter turns it " +
            "into a ToolException; one that does so for a write that may still arrive records it as failed.",
        listOf("late"),
    ) { agent -> agent.from("external").filter { it.writes }.names() },
    OpenPoint(
        "external-answers", Standing.CannotBeVerified,
        "A text that the code behind these writes returns counts as a completed write, also when the text says that it failed.",
        listOf("unsent"),
    ) { agent -> agent.from("external").filter { it.writes }.names() },
    OpenPoint(
        "external-cancellation", Standing.Lost,
        "When the code behind these tools blocks its thread, a cancellation or a time limit does not stop it: it can go on after " +
            "the run ended.",
    ) { agent -> agent.from("external").names() },
    OpenPoint(
        "middleware-answers", Standing.TakenOver,
        "This middleware may answer a tool call in place of the tool. The model then reads the middleware's answer.",
    ) { agent -> agent.answering.ifEmpty { null } },
    OpenPoint(
        "middleware-outcome", Standing.Weaker,
        "The outcome of a call that this middleware answered is what the middleware says it is.",
    ) { agent -> agent.answering.ifEmpty { null } },
    OpenPoint(
        "middleware-effect", Standing.CannotBeVerified,
        "Whether this middleware had an effect of its own outside is not known: no write is recorded for it.",
    ) { agent -> agent.answering.ifEmpty { null } },
    OpenPoint(
        "middleware-replaces-write", Standing.Lost,
        "A write that this middleware answered was not made by its tool, and never counts as a completed write.",
    ) { agent -> agent.answering.ifEmpty { null }.takeIf { agent.writes.isNotEmpty() } },
    OpenPoint(
        "delegated-work", Standing.TakenOver,
        "These tools hand work to another agent. What is open about its writes is in the manifest of that agent, not here.",
    ) { agent -> agent.delegations.names() },
    OpenPoint(
        "outside-the-agent", Standing.Lost,
        "A call that goes around the agent has none of its restrictions, middleware, limits, steps, records and approvals, and no " +
            "manifest shows it: Tool.admit with Admitted.execute, List<Tool>.asUnmanagedPort, ChatModel.asUnmanagedPort, " +
            "ManagedTool.call of a tool without a key, which makes a new key each time, and Server.kaitTools, where the caller " +
            "chooses the key.",
    ) { emptyList() },
)

private fun DeclaredAgent.from(origin: String): List<DeclaredAgent.DeclaredTool> = tools.filter { it.origin == origin }

/**
 * What an agent set up as [manifest] says leaves open, as the rows its manifest shows. The list is complete over the
 * points this version knows, not over the application: a condition sees names and flags, never code.
 */
internal fun notEstablished(manifest: JsonObject): JsonArray {
    val agent = DeclaredAgent(manifest)
    return buildJsonArray {
        for (point in openPoints) {
            val where = point.where(agent) ?: continue
            add(
                buildJsonObject {
                    put("id", point.id)
                    putJsonArray("where") { where.forEach { add(it) } }
                    put("class", point.standing.word)
                    put("says", point.says)
                    putJsonArray("faults") { point.faults.forEach { add(it) } }
                },
            )
        }
    }
}
