package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

@Serializable
private data class AccountCharge(val account: String, val cents: Int)

class WriteHandlerKeyTest {
    @Test
    fun `every writeTool overload hands its handler the idempotency key`() {
        // The Duration parameter mangles the compiled name to writeTool-<hash>; the $default bridges are left out.
        val compiledName = Regex("""writeTool(-[\w-]+)?""")
        val handlers = ToolsBuilder::class.java.declaredMethods.filter { compiledName.matches(it.name) }.map { it.parameterTypes.last() }
        assertEquals(6, handlers.size, "the writeTool overloads compiled into ToolsBuilder")
        assertEquals(
            listOf(Function4::class.java),
            handlers.distinct(),
            "a handler that does not take (input, context, key) cannot pass the key on to the system it writes to",
        )
    }

    @Test
    fun `a declared key reaches the handler on every transient retry`() = runTest {
        val remote = CopyOnWriteArrayList<String>()
        val agent = createAgent<Unit> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("charge", buildJsonObject { put("account", "acme"); put("cents", 1_000) }),
                FakeStep.reply("done"),
            )
            maxRetries = 0
            tools {
                writeTool<AccountCharge>(
                    "charge", "Charge an account",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "charge:${input.account}:${input.cents}" },
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.milliseconds),
                ) { _, _, key ->
                    remote += key
                    if (remote.size == 1) throw IOException("socket timeout after the provider committed")
                    "charged"
                }
            }
        }
        assertEquals("done", agent.invoke("pay", context = Unit).text)
        assertEquals(listOf("charge:acme:1000", "charge:acme:1000"), remote.toList())
    }
}
