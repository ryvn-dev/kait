@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.OperationId
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class OperationIdEncodingTest {
    private val tricky = listOf(
        "", ":", "@", "%", "::", "@@", "%%", ":@", "@:", "%3A", "%40", "%25", "%3a", "%2", "%",
        "a", "b", "c", "a:b", "b:c", "x:y", "y:z", "z", "a@1", "c@1", "1", "0", "1:0", "0:0", "@1", "1@",
        "run-42", "pay-alice", "é", "日本:語", "\uD83D\uDE00", "\uD83D\uDE00:\uD83D\uDE00@1", "%F0%9F", " ", "\n",
    )
    private val numbers = listOf(0, 1, 2, 10, 12, 123)
    private val alphabet = listOf(":", "@", "%", "a", "b", "1", "0", "2", "3", "4", "5", "A", "é", "\uD83D\uDE00")

    private fun randomText(random: Random): String =
        (0 until random.nextInt(0, 7)).joinToString("") { alphabet[random.nextInt(alphabet.size)] }

    private fun stepIds(texts: List<String>): List<String> = texts.filter { it.isNotBlank() }

    private fun ids(texts: List<String>): List<OperationId> {
        val stepKeys = stepIds(texts).flatMap { id -> listOf(StepKey(id, 0), StepKey(id, 1), StepKey(id, 12)) }
        return buildList {
            for (run in texts) {
                for (step in numbers) for (index in numbers) add(OperationId.ToolCall(run, step, index))
                for (key in stepKeys) {
                    add(OperationId.ApprovalCall(run, key))
                    add(OperationId.ToolCall(run, 1, 0, key))
                    add(OperationId.ToolCall(run, 12, 3, key))
                }
                for (callId in texts) add(OperationId.ByCallId(run, callId))
            }
        }
    }

    private fun assertInjective(ids: List<OperationId>) {
        val seen = HashMap<String, OperationId>()
        for (id in ids) {
            val earlier = seen.putIfAbsent(id.encoded, id)
            if (earlier != null) assertEquals(earlier, id, "two operations encode as '${id.encoded}'")
            assertEquals(id, decode(id.encoded), "'${id.encoded}' does not decode back to $id")
        }
    }

    @Test
    fun `distinct operations never share an encoding, whatever their parts contain`() {
        assertInjective(ids(tricky))
    }

    @Test
    fun `random parts with separators, escapes, digits and unicode never collide`() {
        val random = Random(20261221)
        repeat(40) { assertInjective(ids(List(12) { randomText(random) })) }
    }

    @Test
    fun `the colliding operations of the earlier encoding get different ids`() {
        assertNotEquals(
            OperationId.ApprovalCall("a:b", StepKey("c", 1)).encoded,
            OperationId.ApprovalCall("a", StepKey("b:c", 1)).encoded,
        )
        assertNotEquals(
            OperationId.ToolCall("x:y", 1, 0, StepKey("z", 1)).encoded,
            OperationId.ToolCall("x", 1, 0, StepKey("y:z", 1)).encoded,
        )
        assertNotEquals(
            OperationId.ToolCall("r:a@1", 0, 0).encoded,
            OperationId.ToolCall("r", 0, 0, StepKey("a", 1)).encoded,
        )
        assertNotEquals(OperationId.ByCallId("r", "1:0").encoded, OperationId.ToolCall("r", 1, 0).encoded)
        assertNotEquals(OperationId.ByCallId("r", "a@1").encoded, OperationId.ApprovalCall("r", StepKey("a", 1)).encoded)
    }

    @Test
    fun `parts without percent, colon or at sign encode as before`() {
        assertEquals("run-42:2:1", OperationId.ToolCall("run-42", 2, 1).encoded)
        assertEquals("run-42:pay-alice@1:0:0", OperationId.ToolCall("run-42", 0, 0, StepKey("pay-alice", 1)).encoded)
        assertEquals("run-42:book@1", OperationId.ApprovalCall("run-42", StepKey("book", 1)).encoded)
        assertEquals(":call_a", OperationId.ByCallId("", "call_a").encoded)
        assertEquals("a%3Ab:c@1", OperationId.ApprovalCall("a:b", StepKey("c", 1)).encoded)
        assertEquals("t%40acme%25:0:0", OperationId.ToolCall("t@acme%", 0, 0).encoded)
    }

    @Test
    fun `the key fallbacks of a request and of the unmanaged port use the same encoding`() = runTest {
        val keys = mutableListOf<String>()
        val tools = ToolsBuilder<Any?>().apply {
            externalTool(
                "charge", "Charge",
                parameters = buildJsonObject { put("type", "object") },
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = RepeatIsNewWrite,
            ) { _, _, key ->
                keys += key
                "charged"
            }
        }.build()
        val runs = stepIds(tricky)
        for (run in runs) {
            val call = ToolCall("call:$run@1", "charge", buildJsonObject { })
            assertEquals(
                OperationId.ByCallId(run, call.id).encoded,
                ToolCallRequest(call, tools.single()).withRunId(run).idempotencyKey,
            )
            tools.asUnmanagedPort(context = null, runId = run).call(call, step = 3, index = 1)
        }
        assertEquals(runs.map { OperationId.ToolCall(it, 3, 1).encoded }, keys)
    }

    private fun decode(encoded: String): OperationId {
        val fields = encoded.split(':')
        return when {
            fields.size == 2 && '@' in fields[1] -> OperationId.ApprovalCall(text(fields[0]), step(fields[1]))
            fields.size == 2 -> OperationId.ByCallId(text(fields[0]), text(fields[1]))
            fields.size == 3 -> OperationId.ToolCall(text(fields[0]), fields[1].toInt(), fields[2].toInt())
            fields.size == 4 ->
                OperationId.ToolCall(text(fields[0]), fields[2].toInt(), fields[3].toInt(), step(fields[1]))
            else -> error("'$encoded' has ${fields.size} fields")
        }
    }

    private fun step(field: String): StepKey {
        val (id, version) = field.split('@').also { check(it.size == 2) { "'$field' is not <id>@<version>" } }
        return StepKey(text(id), version.toInt())
    }

    private fun text(field: String): String = buildString {
        var i = 0
        while (i < field.length) {
            if (field[i] == '%') {
                append(
                    when (field.substring(i + 1, i + 3)) {
                        "25" -> '%'
                        "3A" -> ':'
                        "40" -> '@'
                        else -> error("'$field' has an unknown escape at $i")
                    },
                )
                i += 3
            } else {
                append(field[i])
                i++
            }
        }
    }
}
