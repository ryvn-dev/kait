package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
private data class DelegateInput(val task: String)

class ChildRunCancellationTest {

    @Test
    fun `cancelling the parent run cancels a caller-owned child run started from a tool`() = runTest {
        val childStarted = CompletableDeferred<Unit>()
        val childCancelled = CompletableDeferred<Unit>()
        val child = createAgent {
            model = FakeModel { _ ->
                childStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    childCancelled.complete(Unit)
                }
            }
            maxRetries = 0
        }
        val parentModel = FakeModel.ofSteps(
            FakeStep.toolCall("delegate", buildJsonObject { put("task", "research") }),
            FakeStep.reply("done"),
        )
        val parent = createAgent {
            model = parentModel
            maxRetries = 0
            tools {
                readTool<DelegateInput>("delegate", "Delegate to a child agent") { input ->
                    child.invoke(input.task).text
                }
            }
        }

        val run = async { parent.invoke("go") }
        childStarted.await()
        run.cancel()

        assertFailsWith<CancellationException> { run.await() }
        assertTrue(childCancelled.isCompleted, "the child run kept running after its caller was cancelled")
        assertEquals(1, parentModel.requests.size)
    }

    @Test
    @Ignore("Runs cannot be started as managed-owned children with an explicit ownership policy yet; only caller-owned invokes exist.")
    fun `a managed-owned child run follows its declared ownership policy when the parent is cancelled`() = runTest {
        // Given a parent run that starts two children through the runtime (not as plain nested invokes):
        //   child A with the policy "cancel with the parent",
        //   child B with the policy "keep running when the parent is cancelled".
        // When the caller cancels the parent run.
        // Then child A ends cancelled and runs no further model or tool step,
        //   child B keeps running under its own run handle until it completes,
        //   both children report the parent's run id as parentRunId and the root run id as rootRunId,
        //   and neither child ever had a later deadline or wider authority than the parent.
        missingRuntime("start() returning a run handle, child run identity, and an ownership policy")
    }
}
