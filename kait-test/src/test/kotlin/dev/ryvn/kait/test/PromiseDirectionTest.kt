package dev.ryvn.kait.test

import dev.ryvn.kait.test.PromiseDirection.Looser
import dev.ryvn.kait.test.PromiseDirection.Other
import dev.ryvn.kait.test.PromiseDirection.Tighter
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Which way each kind of promise changed, and what it takes to accept that. */
class PromiseDirectionTest {
    private fun promises(vararg lines: String?): Promises =
        parsePromises((listOf("kait-promises 2") + lines.filterNotNull()).joinToString("\n"), "promises.txt")

    /** A write tool and a read tool, which both sides of every row have. */
    private val both = arrayOf("agent desk  tool pay  writes  yes", "agent desk  tool look_up  writes  no")

    /** The fact [key] names goes from [old] to [now], which is [direction]; null is a side without the line. */
    private class Row(val key: String, val old: String?, val now: String?, val direction: PromiseDirection)

    private val rows = listOf(
        Row("agent desk  tool pay  approval", "always", "conditional", Looser),
        Row("agent desk  tool pay  approval", "always", "none", Looser),
        Row("agent desk  tool pay  approval", "conditional", "none", Looser),
        Row("agent desk  tool pay  approval-counts", "turn", "call", Looser),
        Row("agent desk  tool pay  allow", "yes", "no", Looser),
        Row("agent desk  tool pay  idempotency-key", "yes", "no", Looser),
        Row("agent desk  tool pay  retry-max-attempts", "1", "3", Looser),
        Row("agent desk  tool pay  retry-max-attempts", "9", "10", Looser),
        Row("agent desk  tool pay  retry-max-attempts", null, "3", Looser),
        Row("agent desk  tool pay  timeout-seconds", "5", "7.5", Looser),
        Row("agent desk  tool pay  timeout-seconds", "5", null, Looser),
        Row("agent desk  limit maxSteps", "8/turn", "10/turn", Looser),
        Row("agent desk  limit timeoutSeconds", "120/invocation", "none", Looser),
        Row("agent desk  limit retries", "0/call", "3/call", Looser),
        Row("agent desk  limit budgetCost#1", "0.5/turn", "0.75/turn", Looser),
        Row("agent desk  limit total:pay#1", "100/storedKey", null, Looser),
        Row("agent desk  restriction open-hours", "set", null, Looser),
        Row("fault  asked-again", "searched", null, Looser),
        Row("rule  \"at most one payout is made\"", "searched", null, Looser),
        Row("history  5c1e", "kept", null, Looser),
        Row("agent desk  limit budgetTokens#1", "9/turn", "8/storedKey", Other),
        Row("agent desk  limit throwOnToolError", "no", "yes", Other),
        Row("agent desk  limit total:pay#1  because", "\"Too much.\"", "\"Too much for one day.\"", Other),
        Row("agent desk  tool pay  approval-editable", "no", "yes", Other),
        Row("agent desk  tool pay  approval-approver-rule", "yes", "no", Other),
        Row("agent desk  tool pay  key-lifetime-seconds", "3600", "86400", Other),
        Row("agent desk  tool pay  description", "\"Pays\"", "\"Pays at once\"", Other),
        Row("agent desk  tool pay  parallel", "no", "yes", Other),
        Row("agent desk  tool pay  origin", "kait", "external", Other),
        Row("agent desk  tool pay  delegates-to", null, "pay", Other),
        Row("agent desk  tool pay  parameters", "{\"required\":[\"id\"]}", "{\"required\":[]}", Other),
        Row("agent desk  tool pay  parameter id", "{\"type\":\"string\"}", "{\"type\":\"integer\"}", Other),
        Row("agent desk  middleware", "none", "\"AuditMiddleware (custom)\"", Other),
        Row("agent desk  store execution", "InMemoryExecutionStore", "JdbcExecutionStore", Other),
        Row("agent desk  model name", "small", "large", Other),
        Row("agent desk  schema-version", "2", "3", Other),
        Row("agent desk  kind", "kait.agent-manifest", "another", Other),
    )

    private fun reverse(direction: PromiseDirection) = when (direction) {
        Looser -> Tighter
        Tighter -> Looser
        Other -> Other
    }

    @Test
    fun `each kind of fact has its direction, and the way back has the reverse`() {
        for (row in rows) {
            fun with(value: String?) = promises(*both, value?.let { "${row.key}  $it" })
            fun changes(old: String?, now: String?) = promiseChanges(with(old), with(now)).map { "${it.direction} $it" }

            assertEquals(listOf("${row.direction} ${row.key}  ${wasAndIsNow(row.old, row.now)}"), changes(row.old, row.now))
            assertEquals(listOf("${reverse(row.direction)} ${row.key}  ${wasAndIsNow(row.now, row.old)}"), changes(row.now, row.old))
        }
    }

    @Test
    fun `there is a row for each kind of fact that the promises of an application can have`() {
        val names = setOf("agent", "tool", "limit", "restriction", "store", "model", "parameter", "fault", "rule", "history")
        fun kindOf(key: List<String>): String {
            val kind = mutableListOf<String>()
            var at = 0
            while (at < key.size) {
                kind += key[at]
                at += if (key[at] in names) 2 else 1
            }
            return kind.joinToString(" ")
        }
        val known = (rows.map { it.key } + "agent desk  tool pay  writes").map { line -> kindOf(promises("$line  x").facts.keys.single()) }.toSet()

        val all = promisesOf("desk", searched(listOf(everySetting())), listOf("5c1e")).facts.keys.map(::kindOf).toSet()

        assertEquals(emptySet(), all - known)
    }

    @Test
    fun `a tool that no longer says that it writes is looser`() {
        val old = promises(*both)
        val now = promises("agent desk  tool pay  writes  no", both[1])

        assertEquals(listOf(Looser), promiseChanges(old, now).map { it.direction })
        assertEquals(listOf(Tighter), promiseChanges(now, old).map { it.direction })
    }

    @Test
    fun `a new tool is one change with its limits, looser when it writes, and one that is gone the reverse`() {
        val wire = arrayOf(
            "agent desk  tool wire  writes  yes", "agent desk  tool wire  approval  always", "agent desk  tool wire  approval-counts  call",
            "agent desk  limit total:wire#1  100/storedKey", "agent desk  limit total:wire#1  because  \"Too much.\"",
        )
        val list = arrayOf("agent desk  tool list  writes  no", "agent desk  tool list  allow  no")

        fun changes(old: Promises, now: Promises) = promiseChanges(old, now).map { "${it.direction} $it" }
        assertEquals(listOf("Looser agent desk  tool wire  absent -> writes"), changes(promises(*both), promises(*both, *wire)))
        assertEquals(listOf("Tighter agent desk  tool wire  writes -> absent"), changes(promises(*both, *wire), promises(*both)))
        assertEquals(listOf("Other agent desk  tool list  absent -> reads"), changes(promises(*both), promises(*both, *list)))
        assertEquals(listOf("Other agent desk  tool list  reads -> absent"), changes(promises(*both, *list), promises(*both)))
    }

    @Test
    fun `a new agent is one change, looser when a tool of it writes, and one that is gone the reverse`() {
        val writer = arrayOf("agent desk/2  tool wire  writes  yes", "agent desk/2  limit maxSteps  8/turn", "agent desk/2  schema-version  2")
        val reader = arrayOf("agent desk/2  tool list  writes  no", "agent desk/2  restriction open-hours  set")

        fun changes(old: Promises, now: Promises) = promiseChanges(old, now).map { "${it.direction} $it" }
        assertEquals(listOf("Looser agent desk/2  absent -> writes"), changes(promises(*both), promises(*both, *writer)))
        assertEquals(listOf("Tighter agent desk/2  writes -> absent"), changes(promises(*both, *writer), promises(*both)))
        assertEquals(listOf("Other agent desk/2  absent -> reads"), changes(promises(*both), promises(*both, *reader)))
        assertEquals(listOf("Other agent desk/2  reads -> absent"), changes(promises(*both, *reader), promises(*both)))
    }

    @Test
    fun `an approval that is gone is one change, and a limit on a tool that stays is its own`() {
        val approved = arrayOf("agent desk  tool pay  approval  always", "agent desk  tool pay  approval-counts  call", "agent desk  tool pay  approval-editable  no")
        val gone = promises(*both, "agent desk  tool pay  approval  none")

        assertEquals(listOf("agent desk  tool pay  approval  always -> none"), promiseChanges(promises(*both, *approved), gone).map { it.toString() })
        assertEquals(listOf("agent desk  tool pay  approval  none -> always"), promiseChanges(gone, promises(*both, *approved)).map { it.toString() })
        assertEquals(
            listOf("agent desk  limit toolCalls:pay#1  3/turn -> absent"),
            promiseChanges(promises(*both, "agent desk  limit toolCalls:pay#1  3/turn"), promises(*both)).map { it.toString() },
        )
    }

    @Test
    fun `the looser changes come first, and the same promises have none`() {
        val old = promises(*both, "agent desk  tool pay  allow  no", "agent desk  tool pay  description  a", "fault  late  searched")
        val now = promises(*both, "agent desk  tool pay  allow  yes", "agent desk  tool pay  description  b")

        assertEquals(listOf(Looser, Tighter, Other), promiseChanges(old, now).map { it.direction })
        assertEquals(emptyList(), promiseChanges(old, old))
    }

    @Test
    fun `a line that a person wrote by hand is compared and never breaks the comparison`() {
        for (line in listOf(
            "agent desk  tool  pay", "agent desk  limit  8", "agent desk  limit maxSteps  many", "agent desk  tool pay  approval  sometimes",
            "agent desk  tool pay  approval-counts  week", "fault  late  searched/often", "agent desk  tool pay  allow  \"yes\"",
        )) {
            assertEquals(1, promiseChanges(promises(*both), promises(*both, line)).size, line)
            assertEquals(1, promiseChanges(promises(*both, line), promises(*both)).size, line)
        }
    }

    // ---- Reasons ----

    private val date = LocalDate.parse("2026-12-28")
    private val always = promises(*both, "agent desk  tool pay  approval  always")
    private val conditional = promises(*both, "agent desk  tool pay  approval  conditional")

    @Test
    fun `a looser promise is not accepted without a reason that says something`() {
        for (reason in listOf(null, "", " ", "\t\n ", "\u200B", "...", "yes", "Yes", " YES! ", "true", "TRUE", "1", "ok", "O.K.", "why")) {
            assertNotNull(reasonRefused(reason), "$reason")
            val message = assertFailsWith<IllegalArgumentException> { always.accepting(conditional, date, reason) }.message.orEmpty()
            assertContains(message, "Nothing was accepted: KAIT_VERIFY_ACCEPT is ")
            assertContains(message, "\n  agent desk  tool pay  approval  always -> conditional\n")
            assertContains(message, "If nobody decided it, undo the change.")
        }
        for (reason in listOf("Finance agreed: under 50 euros no person.", "ตกลงกับฝ่ายการเงินแล้ว", "okay with legal")) assertNull(reasonRefused(reason), reason)
    }

    @Test
    fun `an accepted loosening is kept with its reason and counted, also over later changes`() {
        val once = always.accepting(conditional, date, " Finance agreed: under 50 euros no person. ")
        val twice = once.accepting(promises(*both, "agent desk  tool pay  approval  none"), date.plusDays(1), "The bank asks a person itself.")
        val back = twice.accepting(always, date.plusDays(2), null)

        assertEquals(
            listOf(
                "accepted 2026-12-28 looser  agent desk  tool pay  approval  always -> conditional  because \"Finance agreed: under 50 euros no person.\"",
                "accepted 2026-12-29 looser  agent desk  tool pay  approval  conditional -> none  because \"The bank asks a person itself.\"",
            ),
            back.accepted.map { it.toString() },
        )
        assertEquals(listOf(1, 2, 2), listOf(once, twice, back).map { it.loosenings })
        assertEquals(always.facts, back.facts)
        assertEquals(back.toString(), parsePromises(back.toString(), "promises.txt").toString())
    }

    @Test
    fun `a change that is tighter or other needs no reason and leaves no accepted line`() {
        val described = promises(*both, "agent desk  tool pay  approval  always", "agent desk  tool pay  description  Pays")

        assertEquals(described.toString(), conditional.accepting(described, date, "yes").toString())
        assertEquals(described.toString(), conditional.accepting(described, date, null).toString())
    }
}
