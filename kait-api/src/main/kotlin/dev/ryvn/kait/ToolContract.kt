package dev.ryvn.kait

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
 * [Tool]s, so it is not stated here: whether a call is a stored step, what a resume does with it, what the run record
 * shows, and for a write its approval, idempotency key and retries.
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
     * It is made only for tools that agree with the contract. A tool the contract calls a read and that is a write, or
     * the other way round, one it does not name, and one it names that is not in [tools] throw
     * [IllegalArgumentException] naming each such tool and the fix. So a module's test that asks for its card is also
     * the test that its contract is true of what it registers.
     */
    public fun card(tools: List<Tool>): String {
        val problems = disagreements(tools)
        require(problems.isEmpty()) {
            "The tools do not match the contract of $module, so no card was made. ${problems.joinToString(" ")}"
        }
        return buildString {
            appendLine("Tools of $module")
            tools.groupBy(::behaviour).forEach { (behaviour, alike) ->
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

/** The kind of [tool] and what follows from it and from its declaration, as the lines of a card; the kind comes first. */
@OptIn(ExperimentalKaitApi::class)
private fun behaviour(tool: Tool): List<String> {
    val attempts = (tool.retry as? ToolRetryPolicy.Transient)?.let { "Retries: one call can run the handler up to ${it.maxAttempts} times." }
    if (!tool.writes) {
        return listOfNotNull(
            "read",
            "Stored step: no, except for a call made with callAfterApproval.",
            "On resume: the call runs again, unless the turn had saved its result.",
            attempts,
            "Run record: that a read was called and how it ended. Never the tool's name, arguments or result.",
        )
    }
    val approval = tool.approval
    return listOfNotNull(
        when {
            approval == null -> "write"
            approval.conditional -> "write, a person approves the calls its condition selects"
            else -> "write, a person approves every call"
        },
        "Stored step: yes in a turn (start, resume, streamTurn), its start before the handler runs and its end after. " +
            if (approval == null) "No with invoke or stream." else "invoke and stream refuse the call.",
        "On resume: a call with a stored end gives that result and does not run again. One that started and has no stored " +
            "end does not run again either: the turn fails with KAIT-E126 until you reconcile it.",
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

private fun quoted(names: Collection<String>): String = names.joinToString { "'$it'" }
