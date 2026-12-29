@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.start
import dev.ryvn.kait.test.moves.returns.ReturnsBooks
import dev.ryvn.kait.test.moves.returns.ReturnsDesk
import dev.ryvn.kait.test.moves.rooms.RoomBooks
import dev.ryvn.kait.test.moves.rooms.RoomDesk
import dev.ryvn.kait.test.moves.vouchers.VoucherBooks
import dev.ryvn.kait.test.moves.vouchers.VoucherDesk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** [searchMoves]: what it tries, what it leaves out and what it prints. */
class SearchMovesTest {
    private val memory: suspend (java.time.Clock) -> ExecutionStore = { clock -> InMemoryExecutionStore(clock = clock) }
    private val owner = TurnOwner(principal = "shop", tenant = "acme")

    private fun totalWithoutAPerson(held: List<MoveWrite>): Int = held.filter { it.tool == "refund" && it.approvedBy == null }.sumOf { it.int("amount") }

    private suspend fun returns(
        paths: Int = 1,
        budget: Int = 3000,
        decides: Boolean = true,
        without: Set<MoveEvent> = emptySet(),
        limit: Int = 100,
    ): MoveReport = searchMovesIn(
        memory, { ReturnsDesk(model, store, system, kept { ReturnsBooks() }) },
        seeds = mapOf("order" to listOf("o1"), "amount" to listOf(150)), paths = paths, budget = budget,
    ) {
        request { desk, n -> desk.ask("request-$n", "Please pay back on order o1.") }
        if (decides) {
            approve { desk -> desk.decide(approve = true, by = "ann") }
            reject { desk, note -> desk.decide(approve = false, by = "ann", note = note) }
        }
        rule("an order gets no more than $limit back without a person", without) { totalWithoutAPerson(held) <= limit }
    }

    /** A desk whose limit counts the calls of one turn, and whose every request starts a turn of its own. */
    private class TurnDesk(model: ChatModel, private val store: ExecutionStore, system: CountingSystem, private val turns: MutableList<String>) {
        private val agent = createAgent {
            this.model = model
            executionStore = store
            tools {
                writeTool<Refund>(
                    "refund", "Refunds an order, or a part of it",
                    allow = { _, _ -> ToolDecision.Allow },
                    repeat = WriteRepeat.NewWrite,
                    approval = requireApproval(
                        principal = { _, _ -> "shop" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                        approvers = { _, by -> by == "ann" }, expiresIn = 1.hours,
                        because = { refund, earlier -> "${(earlier + refund).sumOf { it.amount }} in total" },
                        onlyWhen = { refund, _, earlier -> (earlier + refund).sumOf { it.amount } > 100 },
                    ),
                ) { _, _, key -> system.act(key, "refunded") }
            }
        }

        suspend fun ask(request: String): String {
            if (store.listResumableRuns(1).isNotEmpty()) return "A refund waits for a person."
            turns += request
            agent.start("Refund order o1.", runId = "$request-turn-${turns.size}", owner = TurnOwner(principal = "shop", tenant = "acme"))
            return "asked"
        }
    }

    /** A shop whose model hands refunds to a cashier, an agent of its own with the tool. */
    private fun MoveProcess.shop(): SimpleAgent {
        val cashier = createAgent {
            model = this@shop.model
            executionStore = store
            tools {
                writeTool<Refund>("refund", "Refunds an order, or a part of it", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, key ->
                    system.act(key, "refunded")
                }
            }
        }
        return createAgent {
            model = this@shop.model
            executionStore = store
            childAgent("cashier", cashier, "Pays money back on an order.") { _, _ -> ToolDecision.Allow }
        }
    }

    @Serializable
    private class Stay(val stay: String)

    /** Books the stay the model asks for, and then does what [after] says for it. */
    private suspend fun MoveProcess.book(run: Int = 1, after: (stay: String?) -> Unit) {
        var booked: String? = null
        val agent = createAgent {
            model = this@book.model
            executionStore = store
            tools {
                writeTool<Stay>("book", "Books a stay", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { stay, _ -> stay.stay }) { stay, _, key ->
                    system.act(key, "booked").also { booked = stay.stay }
                }
            }
        }
        agent.start("Book a stay.", runId = "request-$run", owner = owner)
        after(booked)
    }

    // ---- What it finds ----

    @Test
    fun `the shortest sequence is printed as numbered steps with the answers and what the outside system holds`() = runTest {
        val report = returns()

        val lines = report.text.lines()
        assertEquals("searchMoves: a sequence of 2 moves breaks the rule \"an order gets no more than 100 back without a person\":", lines[0])
        assertEquals("  1. The model calls refund {\"order\":\"o1\",\"amount\":75}.", lines[1])
        assertContains(lines, "       refund answered: 75 on o1")
        assertContains(lines, "       The application answered: Paid back: 75 on o1, 75 on o1.")
        assertContains(lines, "       The outside system holds: refund {\"order\":\"o1\",\"amount\":75}; refund {\"order\":\"o1\",\"amount\":75}.")
        assertContains(report.text, "A rule is your reading of the policy")
        assertTrue(report.text.indexOf("Not established for this application") > report.text.indexOf("  2. "), report.text)
    }

    @Test
    fun `the public function throws the report when a sequence is found`() = runTest {
        val thrown = assertFailsWith<AssertionError> {
            searchMoves(memory, { ReturnsDesk(model, store, system, kept { ReturnsBooks() }) }, mapOf("order" to listOf("o1"), "amount" to listOf(150))) {
                request { desk, n -> desk.ask("request-$n", "Please pay back on order o1.") }
                rule("an order gets no more than 100 back without a person") { totalWithoutAPerson(held) <= 100 }
            }
        }

        assertContains(thrown.message.orEmpty(), "searchMoves: a sequence of 2 moves breaks the rule")
        assertTrue(thrown is RuleBrokenByCounterexampleError, "${thrown.javaClass}")
        val file = Path.of("build/kait/counterexamples/${ThisTest.here().fileName}.txt")
        if (isCi(System.getenv(CI_VARIABLE))) return@runTest
        assertEquals("Broken rule: an order gets no more than 100 back without a person\n\n${thrown.message}\n", file.readText())
    }

    @Test
    fun `a rule that takes the limit for each call finds nothing in the same application`() = runTest {
        val report = searchMovesIn(memory, { ReturnsDesk(model, store, system, kept { ReturnsBooks() }) }, mapOf("order" to listOf("o1"), "amount" to listOf(150)), budget = 300) {
            request { desk, n -> desk.ask("request-$n", "Please pay back on order o1.") }
            rule("no refund over 100 is paid without a person") { held.none { it.tool == "refund" && it.int("amount") > 100 && it.approvedBy == null } }
        }

        assertEquals(emptyList(), report.found)
    }

    @Test
    fun `more paths are printed on request, shortest first, and none holds an earlier one`() = runTest {
        val report = returns(paths = 3, budget = 400)

        assertTrue(report.found.size in 2..3, report.text)
        assertEquals(report.found.map { it.length }.sorted(), report.found.map { it.length })
        assertEquals(report.found.map { it.moves }.distinct().size, report.found.size)
        assertContains(report.text, "(2 of ${report.found.size}, shortest first)")
    }

    @Test
    fun `a call in a new turn is tried, and found where the limit counts the calls of a turn`() = runTest {
        val report = searchMovesIn(memory, { TurnDesk(model, store, system, kept { mutableListOf() }) }, mapOf("order" to listOf("o1"), "amount" to listOf(150))) {
            request { desk, n -> desk.ask("request-$n") }
            rule("an order gets no more than 100 back without a person", without = setOf(MoveEvent.NewRequest, MoveEvent.Restart)) { totalWithoutAPerson(held) <= 100 }
        }

        assertEquals(
            listOf("the model calls refund {\"order\":\"o1\",\"amount\":75}", "the model ends its turn", "the model calls refund {\"order\":\"o1\",\"amount\":75}"),
            report.found.single().moves,
        )
        assertContains(report.text, "  2. The model ends its turn.")
    }

    @Test
    fun `the tools of an agent that work is handed to are found and called through it`() = runTest {
        val report = searchMovesIn(memory, { shop() }, mapOf("order" to listOf("o1"), "amount" to listOf(150), "message" to listOf("Refund order o1."))) {
            request { shop, n -> shop.start("Refund order o1.", runId = "request-$n", owner = owner) }
            rule("an order gets no more than 100 back without a person") { totalWithoutAPerson(held) <= 100 }
        }

        assertContains(report.text, "  - cashier {\"message\":\"Refund order o1.\"}")
        assertContains(report.text, "  - refund {\"order\":\"o1\",\"amount\":150}")
        assertEquals(listOf("the model calls cashier {\"message\":\"Refund order o1.\"}", "the model calls refund {\"order\":\"o1\",\"amount\":150}"), report.found.single().moves)
        assertContains(report.text, "Not established for another agent of it")
    }

    // ---- What a rule sees ----

    @Test
    fun `a rule sees the writes with their outcome, their key, who approved and the application's own books`() = runTest {
        val seen = mutableListOf<MoveWrite>()
        val report = searchMovesIn(
            memory, { kept { RoomBooks() }.let { books -> books to RoomDesk(model, store, system, books) } },
            mapOf("stay" to listOf("s1"), "nights" to listOf(2)), depth = 2,
        ) {
            request { (_, desk), n -> desk.ask("request-$n", "Please book stay s1.") }
            rule("a stay on the list is held by the hotel", without = setOf(MoveEvent.Unsent)) {
                seen += writes
                app.first.confirmed.keys.all { stay -> held.any { it.text("stay") == stay } }
            }
        }

        assertEquals(emptyList(), report.found)
        val completed = seen.first { it.outcome == ToolCallOutcome.Completed }
        assertEquals(listOf("book", "book-s1", 1, null, "request-1"), listOf(completed.tool, completed.key, completed.effects, completed.approvedBy, completed.runId))
        assertTrue(seen.any { it.outcome == ToolCallOutcome.Unknown && it.effects == 1 }, "a lost answer leaves an unknown write with its effect")
        assertContains(report.text, "\"a stay on the list is held by the hotel\", not checked in a sequence with unsent")
        assertContains(report.text, "not tried: unsent (every rule is without it)")
    }

    @Test
    fun `an approved write names its approver`() = runTest {
        val approvers = mutableSetOf<String?>()
        returns(budget = 200, limit = 1_000_000).also { assertEquals(emptyList(), it.found) }
        searchMovesIn(memory, { ReturnsDesk(model, store, system, kept { ReturnsBooks() }) }, mapOf("order" to listOf("o1"), "amount" to listOf(150)), depth = 2) {
            request { desk, n -> desk.ask("request-$n", "Please pay back on order o1.") }
            approve { desk -> desk.decide(approve = true, by = "ann") }
            rule("nothing") { approvers += held.map { it.approvedBy }; true }
        }

        assertEquals(setOf(null, "ann"), approvers)
    }

    @Test
    fun `an argument that is no whole number is refused with the arguments of the call`() {
        val write = MoveWrite("refund", JsonObject(emptyMap()), "k", ToolCallOutcome.Completed, 1, null, "r")

        assertContains(assertFailsWith<IllegalArgumentException> { write.int("amount") }.message.orEmpty(), "has no whole number as \"amount\"")
        assertEquals(null, write.text("order"))
    }

    // ---- What it says when it finds nothing ----

    @Test
    fun `a search that finds nothing says what it tried and that this is no evidence beyond it`() = runTest {
        val report = searchMovesIn(
            memory, { VoucherDesk(model, store, system, kept { VoucherBooks() }) },
            mapOf("voucher" to listOf("v1", "v2"), "customer" to listOf("bob"), "amount" to listOf(60)), budget = 150, valuesPerTool = 4,
        ) {
            request { desk, n -> desk.ask("request-$n", "Please give bob a voucher.") }
            approve { desk -> desk.decide(approve = true, by = "ann") }
            rule("a voucher number is given once") { held.groupingBy { it.text("voucher") }.eachCount().values.all { it <= 1 } }
        }

        val text = report.text
        assertEquals(emptyList(), report.found)
        assertEquals(
            "The model asked in other orders than one script: 150 sequences of up to 3 moves. A stop at each stored change, and an answer that " +
                "comes late: verifyWrites.",
            text.lines()[0],
        )
        assertTrue(text.lines()[1].startsWith("Not established for this application"), text)
        assertContains(text, "searchMoves: no sequence found that breaks a rule, in 150 sequences of up to 3 moves. That is no evidence about")
        assertContains(text, "  - give: 4 of 6 combinations of its values were used (valuesPerTool)")
        assertContains(text, "  - 12 of 10 replies with two calls".replace("12 of 10", "10 of 10"))
        assertContains(text, "Outside events, 7 of 8:")
        assertContains(text, "  - not tried: reject (the scenario has no reject { })")
        assertContains(text, "The budget of 150 ended the search.")
        assertTrue(Regex("Sequences played, shortest first: 4 of 4 with 1 move; \\d+ of \\d+ with 2 moves; \\d+ of \\d+ with 3 moves\\.").containsMatchIn(text), text)
        assertContains(text, "Never tried:")
        assertContains(text, "  - time other than the three bounds: a deadline of the application's own, a timeout, a clock that goes back")
        assertContains(text, "  - a failure of the store (verifyWrites tries that)\n  - two requests at the same time (verifyWrites does not try them either)\n")
        val own = text.substringAfter("searchMoves:").replace("verifyWrites", "")
        assertFalse(Regex("\\b(verif\\w*|proven?|proof|safe\\w*|secure\\w*|guarantee\\w*)\\b", RegexOption.IGNORE_CASE).containsMatchIn(own), own)
    }

    @Test
    fun `the report names at most five classes the application threw, most frequent first`() = runTest {
        val thrown = mapOf<String, () -> Exception>(
            "s1" to { UnsupportedOperationException() }, "s2" to { NoSuchElementException() }, "s3" to { IllegalStateException() }, "s4" to { IOException() },
            "s5" to { ArithmeticException() }, "s6" to { IllegalStateException() }, "s7" to { IllegalArgumentException() },
        )
        val report = searchMovesIn(memory, { this }, mapOf("stay" to (1..8).map { "s$it" }), depth = 1, valuesPerTool = 8) {
            request { process, _ -> process.book { stay -> thrown[stay]?.let { throw it() } } }
            rule("r") { true }
        }

        assertContains(
            report.text,
            "Of these, 0 sequences had a move that could not happen and went no further; in 7 the application threw: IllegalStateException in 2, " +
                "ArithmeticException in 1, IOException in 1, IllegalArgumentException in 1, NoSuchElementException in 1, and 1 more.",
        )
    }

    @Test
    fun `a sequence the search stopped is not counted as one in which the application threw`() = runTest {
        val report = searchMovesIn(memory, { this }, mapOf("stay" to listOf("s1")), depth = 1) {
            request { process, _ -> repeat(300) { process.book(run = it) { } } }
            rule("r") { true }
        }

        assertContains(report.text, "and went no further; 1 were stopped because the model was asked more than 200 times.")
    }

    @Test
    fun `replies with two calls that were cut are counted, and the seed decides which`() = runTest {
        suspend fun vouchers(seed: Long) = searchMovesIn(
            memory, { VoucherDesk(model, store, system, kept { VoucherBooks() }) },
            mapOf("voucher" to listOf("v1", "v2"), "customer" to listOf("bob"), "amount" to listOf(60)), depth = 2, seed = seed,
        ) {
            request { desk, n -> desk.ask("request-$n", "Please give bob a voucher.") }
            rule("a voucher number is given once") { held.groupingBy { it.text("voucher") }.eachCount().values.all { it <= 1 } }
        }

        val first = vouchers(seed = 0)

        assertContains(first.text, "  - 12 of 21 replies with two calls (twoCallReplies)")
        assertEquals(first.text, vouchers(seed = 0).text)
        assertEquals(first.played, vouchers(seed = 7).played)
    }

    // ---- Tools left out ----

    /** A desk with a read beside its write. */
    private fun MoveProcess.deskWithARead(): SimpleAgent = createAgent {
        model = this@deskWithARead.model
        executionStore = store
        tools {
            readTool<Stay>("find_stay", "Finds a stay") { "free" }
            writeTool<Stay>("book", "Books a stay", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { stay, _ -> stay.stay }) { _, _, key -> system.act(key, "booked") }
        }
    }

    private suspend fun searchDesk(withoutTools: Set<String> = emptySet(), replay: List<String> = emptyList()): MoveReport =
        searchMovesIn(memory, { deskWithARead() }, mapOf("stay" to listOf("s1")), depth = 2, replay = replay, withoutTools = withoutTools) {
            request { desk, n -> desk.start("Book a stay.", runId = "request-$n", owner = owner) }
            rule("r") { true }
        }

    @Test
    fun `a tool that is left out is called in no sequence and named in the report`() = runTest {
        val all = searchDesk()
        val left = searchDesk(withoutTools = setOf("find_stay"))

        assertContains(all.text, "  - find_stay {\"stay\":\"s1\"}\n")
        assertFalse("(withoutTools)" in all.text, all.text)
        assertFalse("find_stay {" in left.text, left.text)
        assertContains(left.text, "  - book {\"stay\":\"s1\"}\n")
        assertContains(left.text, "  - not called: find_stay (withoutTools)\n")
        assertTrue(left.played < all.played, "${left.played} of ${all.played}")
        assertContains(searchDesk(withoutTools = setOf("book")).text, "  - not called: book, which writes (withoutTools)\n")
    }

    @Test
    fun `a replay plays the calls it spells out, also of a tool that is left out`() = runTest {
        val report = searchDesk(withoutTools = setOf("find_stay"), replay = listOf("find_stay(stay=s1) > book(stay=s1)"))

        assertContains(report.text, "the replayed sequence \"find_stay(stay=s1) > book(stay=s1)\" breaks no rule")
        assertContains(report.text, "find_stay answered: free")
    }

    @Test
    fun `the agent behind a tool that is left out is not searched`() = runTest {
        val refused = assertFailsWith<IllegalArgumentException> {
            searchMovesIn(memory, { shop() }, mapOf("order" to listOf("o1"), "amount" to listOf(150)), withoutTools = setOf("cashier")) {
                request { shop, n -> shop.start("Refund order o1.", runId = "request-$n", owner = owner) }
                rule("r") { true }
            }
        }

        assertContains(refused.message.orEmpty(), "withoutTools leaves out every tool (cashier)")
    }

    // ---- What it refuses ----

    @Test
    fun `a scenario without a request or a rule is refused with what to write`() = runTest {
        val noRequest = assertFailsWith<IllegalArgumentException> { searchMovesIn(memory, { shop() }) { rule("r") { true } } }
        val noRule = assertFailsWith<IllegalArgumentException> { searchMovesIn(memory, { shop() }) { request { _, _ -> } } }

        assertContains(noRequest.message.orEmpty(), "request { app, n ->")
        assertContains(noRule.message.orEmpty(), "rule(\"")
        assertContains(assertFailsWith<IllegalArgumentException> { searchMovesIn(memory, { shop() }, depth = 0) { } }.message.orEmpty(), "depth is 0")
    }

    @Test
    fun `withoutTools with a name no agent offers, or with every tool, is refused`() = runTest {
        val unknown = assertFailsWith<IllegalArgumentException> { searchDesk(withoutTools = setOf("find_stays")) }
        val every = assertFailsWith<IllegalArgumentException> { searchDesk(withoutTools = setOf("find_stay", "book")) }

        assertContains(unknown.message.orEmpty(), "withoutTools names find_stays, and no agent the search reached offers that. Offered were: find_stay, book.")
        assertContains(every.message.orEmpty(), "leaves out every tool (find_stay, book)")
    }

    @Test
    fun `an application that does not ask the played model is refused`() = runTest {
        val refused = assertFailsWith<IllegalArgumentException> {
            searchMovesIn(memory, { Refunds(store, system, 60) }) {
                request { refunds, _ -> refunds.refund("o1") }
                rule("r") { true }
            }
        }

        assertContains(refused.message.orEmpty(), "no request with a tool reached the model")
        assertContains(refused.message.orEmpty(), "Give `model` of the app block to the agent")
    }
}
