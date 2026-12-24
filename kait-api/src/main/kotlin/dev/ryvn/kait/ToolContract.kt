package dev.ryvn.kait

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Experimental: what a tools module promises about the tools it registers, published by the module and printed by
 * [card] as a short text. A module offers it from a function beside its kit:
 *
 * ```
 * public fun orderToolsContract(): ToolContract = ToolContract(
 *     module = "order-tools",
 *     reads = listOf("find_order"),
 *     writes = listOf("cancel_order"),
 *     guarantees = listOf("An order of another customer is never shown or cancelled."),
 *     notGuaranteed = listOf("That a cancelled order is refunded."),
 * )
 * ```
 *
 * The module states three things: the name of every tool it registers, under [reads] or [writes]; what it guarantees;
 * and what a reader might expect of it and does not get. Everything else on the card follows from the registered
 * [Tool]s, so it is not stated here: whether a call is a stored step, what a resume and a read step do with it, what the
 * run record shows, and for a write its approval, whether a rule decides on it, its limits over every run, idempotency key
 * and retries.
 *
 * [guarantees] and [notGuaranteed] are the module's word. Kait prints them and checks neither them nor that a tool
 * registered as a read changes nothing.
 *
 * Throws [IllegalArgumentException] when [module] or an entry is blank, there is no tool, a tool is named twice, or
 * [guarantees] or [notGuaranteed] is empty: every module has a limit its user should know.
 */
@ExperimentalKaitApi
public class ToolContract(
    private val module: String,
    private val reads: List<String> = emptyList(),
    private val writes: List<String> = emptyList(),
    private val guarantees: List<String>,
    private val notGuaranteed: List<String>,
) {
    init {
        require(module.isNotBlank()) { "ToolContract needs module: pass the name users know the tools module by." }
        val names = reads + writes
        require(names.isNotEmpty()) { "The contract of $module names no tool. List each tool it registers under reads or writes." }
        val twice = names.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        require(twice.isEmpty()) {
            "The contract of $module names ${quoted(twice)} more than once. List each tool once, under reads or under writes."
        }
        require(guarantees.isNotEmpty() && notGuaranteed.isNotEmpty()) {
            "The contract of $module needs at least one entry in guarantees and one in notGuaranteed: say what a user of " +
                "the module can rely on, and what they must see to themselves."
        }
        require((names + guarantees + notGuaranteed).none { it.isBlank() }) {
            "The contract of $module has a blank entry. Write it out or remove it."
        }
    }

    /**
     * The card of [tools], the ones the module registered: `ToolsBuilder<C>().apply { orderTools() }.build()`. It is
     * plain text for a person or a coding agent, with no promise about its wording.
     *
     * A limit on calls is the agent's, not the tool's, so a card says one only when it gets the [manifest] of the agent the
     * tools are registered in (`agent.manifest()`): then each tool shows every `toolCallLimitMiddleware` that counts its
     * calls, by its name there, such as `toolCalls:cancel_order#1`, and a tool with an approval says whether an approver
     * may change its arguments, as the manifest's `approval.editable` has it. A manifest without one of the tools, without
     * `limits.declared`, or without `approval.editable` for a tool that has an approval, throws [IllegalArgumentException].
     *
     * It is made only for tools that agree with the contract. A tool the contract calls a read and that is a write, or
     * the other way round, one it does not name, and one it names that is not in [tools] throw
     * [IllegalArgumentException] naming each such tool and the fix. So a module's test that asks for its card is also
     * the test that its contract is true of what it registers.
     */
    public fun card(tools: List<Tool>, manifest: JsonObject? = null): String {
        val problems = disagreements(tools)
        require(problems.isEmpty()) {
            "The tools do not match the contract of $module, so no card was made. ${problems.joinToString(" ")}"
        }
        return buildString {
            appendLine("Tools of $module")
            tools.groupBy { tool -> behaviour(tool, manifest?.let { callLimits(tool, it) }, manifest?.let { approverChanges(tool, it) }) }.forEach { (behaviour, alike) ->
                appendLine()
                appendLine("${alike.joinToString { it.name }}: ${behaviour.first()}")
                behaviour.drop(1).forEach { appendLine("- $it") }
            }
            appendLine()
            appendLine("Guaranteed by the module (its own word, not checked by Kait):")
            guarantees.forEach { appendLine("- $it") }
            appendLine()
            appendLine("Not guaranteed:")
            append(notGuaranteed.joinToString("\n") { "- $it" })
        }
    }

    override fun toString(): String = "ToolContract(module=$module, reads=$reads, writes=$writes)"

    private fun disagreements(tools: List<Tool>): List<String> {
        val registered = tools.map { it.name }
        return tools.mapNotNull { tool ->
            when {
                tool.name in reads && tool.writes ->
                    "Tool '${tool.name}' is a write, but the contract lists it under reads: move it to writes, or register " +
                        "it with readTool if it changes nothing."
                tool.name in writes && !tool.writes ->
                    "Tool '${tool.name}' is a read, but the contract lists it under writes: move it to reads, or register " +
                        "it with writeTool if it changes something."
                tool.name !in reads && tool.name !in writes ->
                    "Tool '${tool.name}' is not in the contract: add it to reads or writes, or pass only the module's own tools."
                else -> null
            }
        } + (reads + writes).filter { it !in registered }.map {
            "Tool '$it' is in the contract and was not passed: register it, or take it out of the contract."
        }
    }
}

/**
 * The kind of [tool] and what follows from it and from its declaration, as the lines of a card; the kind comes first.
 * ToolContractResumeTest runs each line about a stored step or a resume, and fails on one it does not know.
 */
@OptIn(ExperimentalKaitApi::class)
private fun behaviour(tool: Tool, limits: String?, changes: String?): List<String> {
    val attempts = (tool.retry as? ToolRetryPolicy.Transient)?.let { "Retries: one call can run the handler up to ${it.maxAttempts} times." }
    if (!tool.writes) {
        return listOfNotNull(
            "read",
            limits,
            "Stored step: no, except for a call made with callAfterApproval. A readStep or durableStep stores what its block " +
                "returns, not the call.",
            "On resume: the call runs again, unless the turn had saved its result.",
            "In the block of a readStep: runs again whenever the block does, until the step has a stored end.",
            attempts,
            "Run record: that a read was called and how it ended. Never the tool's name, arguments or result.",
        )
    }
    val approval = tool.approval
    return listOfNotNull(
        when {
            approval == null -> "write"
            approval.conditional -> "write, a rule decides which calls a person approves"
            else -> "write, a person approves every call"
        },
        approval?.let(::rule),
        changes,
        limits,
        storedLimits(tool),
        "Stored step: yes in a turn (start, resume, streamTurn) and with callAfterApproval, its start before the handler " +
            "runs and its end after. " +
            if (approval == null && tool.limits.isEmpty()) {
                "No with invoke, stream or a run scope's tools port."
            } else {
                "invoke, stream and a run scope's tools port refuse the call."
            },
        "On resume, a call with a stored end: gives that result and does not run again.",
        "On resume, a call that started and has no stored end: does not run again, and the turn does not complete until you " +
            "reconcile the call (KAIT-E126).",
        *resumedApproval(approval),
        "In the block of a readStep: refused with KAIT-E146 before its allow check, since the block may run again.",
        if (tool.hasIdempotencyKey) {
            "Repeated call: the handler gets an idempotency key derived from the call. The system it writes to has to drop the repeat."
        } else {
            "Repeated call: a new write (WriteRepeat.NewWrite), with no key derived from the call."
        },
        attempts,
        "Run record: that a write was called and how it ended. Never its arguments, result or idempotency key, and the " +
            "tool's name only for a write of a child agent.",
    )
}

/** What the `onlyWhen` of [approval] reads and where its reason appears; null when every call needs a person. */
@OptIn(ExperimentalKaitApi::class)
private fun rule(approval: ToolApproval<*, *>): String? = when {
    !approval.conditional -> null
    approval.cumulative ->
        "Approval: in a turn, a rule decides which calls need a person, counting the turn's earlier calls of this tool. A " +
            "call it throws for needs one too. It writes its reason for each call: the approver reads it as PendingApproval.because."
    else ->
        "Approval: in a turn, a rule decides which calls need a person, from each call alone. A call it throws for " +
            "needs one too. The approver gets no reason: PendingApproval.because is null."
}

/** What the calls of [tool] count over every run and what becomes of one that would go over; null without such a limit. */
@OptIn(ExperimentalKaitApi::class)
private fun storedLimits(tool: Tool): String? {
    if (tool.limits.isEmpty()) return null
    val each = tool.limits.withIndex().joinToString { (index, limit) -> "at most ${limit.max} (${limitName(tool.name, index)})" }
    return "Limit over every run: $each, each for one key. A call holds its amount when it starts, uses it when it completes and " +
        "gives it back when it fails; with an unknown outcome it keeps it until the call is reconciled. A call that would go over " +
        if (tool.approval == null) {
            "does not run, and the model reads why."
        } else {
            "waits for a person, who reads that in PendingApproval.because."
        }
}

/** What a resume does with the calls [approval] is for; nothing to say without one. */
@OptIn(ExperimentalKaitApi::class)
private fun resumedApproval(approval: ToolApproval<*, *>?): Array<String?> = if (approval == null) emptyArray() else arrayOf(
    "On resume, while a call of the reply waits for a person: no write of that reply runs, and the turn waits again.",
    "On resume, a call a person was asked about: runs only under an approval that has not expired, and only for the " +
        "principal, tenant and domain version it was given for.",
    when {
        !approval.conditional -> null
        approval.cumulative ->
            "On resume, a call the rule let through: the rule is asked again as long as no write of the reply has started. It " +
                "can add a person and never takes one away."
        else -> "On resume, a call the rule let through: the stored answer holds, and the rule is not asked again."
    },
)

/** What the `limits.declared` of an agent's [manifest] says of the calls of [tool]: a limit on it alone, or on every tool. */
private fun callLimits(tool: Tool, manifest: JsonObject): String {
    val declared = requireNotNull((manifest["limits"] as? JsonObject).entries("declared")) {
        "The manifest has no limits.declared, so no card was made. Pass agent.manifest() of the agent the tools are registered in."
    }
    require(manifest.entries("tools").orEmpty().any { it.text("name") == tool.name }) {
        "The manifest is of an agent without tool '${tool.name}', so no card was made. Pass agent.manifest() of the agent the " +
            "tools are registered in."
    }
    val limits = declared.mapNotNull { limit ->
        val name = limit.text("name")
        val counted = when (name.substringBeforeLast('#')) {
            "toolCalls:${tool.name}" -> "this tool"
            "toolCalls" -> "all tools"
            else -> return@mapNotNull null
        }
        "${limit.text("max")} of $counted in one ${limit.text("scope")} ($name)"
    }
    return if (limits.isEmpty()) {
        "Call limit: none in the agent's manifest."
    } else {
        "Call limit: ${limits.joinToString()}, counted on over a resume. A call over a limit does not run, and the turn ends " +
            "with KAIT-E102."
    }
}

/** Whether the [manifest] of an agent lets an approver change the arguments of [tool]; null for a tool without an approval. */
@OptIn(ExperimentalKaitApi::class)
private fun approverChanges(tool: Tool, manifest: JsonObject): String? {
    if (tool.approval == null) return null
    val declared = manifest.entries("tools").orEmpty().firstOrNull { it.text("name") == tool.name }?.get("approval") as? JsonObject
    val editable = requireNotNull((declared?.get("editable") as? JsonPrimitive)?.content?.toBooleanStrictOrNull()) {
        "The manifest lists tool '${tool.name}' without approval.editable, so no card was made. Pass agent.manifest() of the " +
            "agent the tools are registered in."
    }
    return if (editable) {
        "Approver's changes: an approver may approve the call with other arguments. They run in place of the model's, once, " +
            "for the same principal, tenant and domain version."
    } else {
        "Approver's changes: none. An approval with other arguments is refused with KAIT-E140 and no decision is recorded."
    }
}

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.content.orEmpty()

private fun JsonObject?.entries(key: String) = (this?.get(key) as? JsonArray)?.filterIsInstance<JsonObject>()

private fun quoted(names: Collection<String>): String = names.joinToString { "'$it'" }
