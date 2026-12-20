package dev.ryvn.kait

import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@Serializable
private data class BridgeProbe(val name: String)

/** Call sites of the stable inline structured calls, compiled the way a consumer's code is. */
private object StructuredCallSites {
    suspend fun value(agent: Agent<Unit>): BridgeProbe = agent.invoke<BridgeProbe>("x", context = Unit)

    suspend fun result(agent: Agent<Unit>): StructuredResult<BridgeProbe> =
        agent.invokeStructured<BridgeProbe>("x", context = Unit)

    suspend fun simpleValue(agent: SimpleAgent): BridgeProbe = agent.invoke<BridgeProbe>("x")

    suspend fun simpleResult(agent: SimpleAgent): StructuredResult<BridgeProbe> =
        agent.invokeStructured<BridgeProbe>("x")
}

class StableInlineBridgeTest {
    @Test
    fun `stable inline structured calls compile to no experimental declaration`() {
        val type = StructuredCallSites::class.java
        val bytes = type.getResourceAsStream("/" + type.name.replace('.', '/') + ".class")!!.use { it.readBytes() }
        val constants = String(bytes, Charsets.ISO_8859_1)
        assertTrue("dev/ryvn/kait/Agent" in constants, "the call sites do not reach Agent at all")
        assertTrue("invokeStructuredOutput" !in constants, "a stable inline call inlined invokeStructuredOutput")
        assertTrue("dev/ryvn/kait/StructuredOutput" !in constants, "a stable inline call inlined StructuredOutput")
    }
}
