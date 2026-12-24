@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.StorePoint
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class Listing(val of: String)

@Serializable
private data class Archive(val name: String)

/** A turn whose tools return more than the model is sent, with the process stopped before, after and in place of every change it stores. */
class KeptOutputCrashTest {
    private val owner = TurnOwner(principal = "shop", tenant = "acme")
    private val lines = (1..300).joinToString("\n") { "line $it" }

    /** The reads that ran though the run already held their end. */
    private val ranAgain = CopyOnWriteArrayList<String>()

    /** Two reads and a write, all cut, then another cut read, then the second page of the first. */
    private fun CrashTest.Process.agent(model: ChatModel): SimpleAgent = createAgent {
        this.model = model
        executionStore = store
        maxToolOutputChars = 100
        tools {
            readTool<Listing, ToolContent>("list_files", "Lists files") { listing ->
                val step = mapOf("a" to "tool-call:0:0", "b" to "tool-call:0:1", "c" to "tool-call:1:0").getValue(listing.of)
                if (store.loadRun("r1")!!.steps.any { it.step.id == step }) ranAgain += listing.of
                ToolContent("${listing.of}: $lines").withArtifact("of", listing.of)
            }
            writeTool<Archive>(
                "archive", "Archives a file", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { archive, _ -> "archive-${archive.name}" },
            ) { _, _, key -> system.act(key, "archived $lines") }
        }
    }

    private fun list(of: String) = FakeStep.toolCall("list_files", """{"of":"$of"}""")

    private fun model() = FakeModel.byRound(
        FakeStep.toolCalls(list("a"), list("b"), FakeStep.toolCall("archive", """{"name":"x"}""")),
        FakeStep.toolCalls(list("c")),
        FakeStep.toolCalls(FakeStep.toolCall("read_tool_output", """{"output":"tool-call:0:0","from":100}""")),
        FakeStep.reply("Archived."),
    )

    private suspend fun CrashTest.Process.recover(model: ChatModel): Turn {
        while (true) {
            try {
                return if (store.loadRun("r1") == null) {
                    agent(model).start("Archive", runId = "r1", owner = owner)
                } else {
                    agent(model).resume("r1", owner)
                }
            } catch (e: ExecutionConflictException) {
                val step = e.step.takeIf { e.reason == ExecutionConflictReason.StepOutcomeUnknown } ?: throw e
                val answer = system.find("archive-x")
                if (answer != null) store.reconcileCompleted("r1", step, answer) else store.reconcileFailed("r1", step, "not archived")
            }
        }
    }

    @Test
    fun `no crash runs a kept read again, or changes what the model or the application gets of it`() = runBlocking {
        val models = CopyOnWriteArrayList<FakeModel>()
        val completed = CopyOnWriteArrayList<AgentResult>()
        val points = CrashTest.atEveryPoint(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            run = { agent(model()).start("Archive", runId = "r1", owner = owner) },
            restart = { recover(model().also { models += it }) },
            downtime = 10.minutes,
        ) { crash ->
            crash.system.assertNoDuplicateEffects()
            assertEquals(emptyList(), ranAgain.toList(), "a read ran again though the run held its end")
            val finished = (crash.returnedAfterRestart.exceptionOrNull() as? ExecutionConflictException)?.reason == ExecutionConflictReason.RunFinished
            if (finished) return@atEveryPoint
            val result = assertIs<Turn.Completed>(crash.returnedAfterRestart.getOrThrow()).result.also { completed += it }
            val reads = result.toolCalls.filter { it.toolName == "list_files" }
            assertEquals(listOf("a", "b", "c"), reads.map { it.content?.artifact<String>("of") })
            assertEquals(List(3) { lines.length + 3 }, reads.map { it.fullLength })
            val stored = crash.storedAfterRestart!!
            for (read in reads) {
                val end = stored.steps.single { it.step == read.step }
                assertTrue("\"length\":${lines.length + 3}" in end.toString(), "$end")
            }
            val page = result.toolCalls.single { it.toolName == "read_tool_output" }.content!!
            assertEquals("a: $lines".substring(100, 200), page.text.substringBefore("\n\n["))
            val sent = models.last().requests.lastOrNull()?.messages.orEmpty().filterIsInstance<Message.ToolOutput>().map { it.text }
            if (sent.isNotEmpty()) assertEquals(result.toolCalls.map { it.content?.text }, sent)
        }
        val ends = points.filter { it.change == StorePoint.StepEnd }.map { it.step?.id }.toSet()
        assertEquals(setOf<String?>("tool-call:0:0", "tool-call:0:1", "tool-call:0:2", "tool-call:1:0"), ends)
        assertTrue(completed.size > 10, "only ${completed.size} rounds went on to an answer")
    }
}
