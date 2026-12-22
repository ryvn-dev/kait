package dev.ryvn.kait.mcp

import dev.ryvn.kait.KaitConfigurationException
import java.security.MessageDigest
import java.util.HexFormat
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool

private const val PIN_PREFIX = "sha256:"
private val PIN = Regex("$PIN_PREFIX[0-9a-f]{64}")
private val TOOL_NAME = Regex("[a-zA-Z0-9_-]{1,64}")

/** The descriptions a person reviewed, by tool name, as SHA-256 digests; built before the server is asked for anything. */
internal class DescriptionPins(pins: Map<String, String>, readOnly: Set<String>) {
    private val digests: Map<String, ByteArray>

    init {
        val problems = buildList {
            if (pins.isEmpty()) add("pins is empty")
            for ((name, pin) in pins) {
                if (!TOOL_NAME.matches(name)) add("'$name' is not a tool name Kait can register (letters, digits, _ and -, 1 to 64 characters)")
                if (!PIN.matches(pin)) add("the pin of '$name' is not $PIN_PREFIX and 64 lowercase hex digits")
            }
            for (name in readOnly - pins.keys) add("readOnly names '$name', which has no pin")
        }
        if (problems.isNotEmpty()) throw refused(problems, "Name every tool to import in pins; a pin is $HOW_TO_PIN.")
        digests = pins.mapValues { (_, pin) -> HexFormat.of().parseHex(pin.removePrefix(PIN_PREFIX)) }
    }

    /** The pinned tools among [discovered], in the server's order, once every one of them has the description it is pinned to. */
    fun select(discovered: List<McpTool>): List<McpTool> {
        val offered = discovered.filter { it.name in digests }.groupBy { it.name }
        val problems = digests.mapNotNull { (name, digest) -> problem(name, digest, offered[name].orEmpty()) }
        if (problems.isNotEmpty()) {
            throw refused(
                problems,
                "Read the description the server sends now; if you accept it, replace the pin, otherwise leave the tool " +
                    "out of pins. A pin is $HOW_TO_PIN.",
            )
        }
        return discovered.filter { it.name in digests }
    }

    private fun problem(name: String, digest: ByteArray, offered: List<McpTool>): String? = when (offered.size) {
        0 -> "the server does not offer '$name'"
        1 -> {
            val actual = digestOf(offered.single().effectiveDescription)
            when {
                actual == null -> "the description of '$name' is not valid Unicode text"
                !MessageDigest.isEqual(digest, actual) -> "the description of '$name' is not the pinned one"
                else -> null
            }
        }
        else -> "the server offers '$name' ${offered.size} times"
    }

    // A lone surrogate has no UTF-8 form; encoding it as '?' would let two descriptions share one digest.
    private fun digestOf(description: String): ByteArray? = try {
        MessageDigest.getInstance("SHA-256").digest(description.encodeToByteArray(throwOnInvalidSequence = true))
    } catch (_: CharacterCodingException) {
        null
    }

    private fun refused(problems: List<String>, fix: String) = KaitConfigurationException(
        "KAIT-E229",
        "No MCP tool was imported: ${problems.joinToString("; ")}. $fix",
    )

    private companion object {
        const val HOW_TO_PIN = "$PIN_PREFIX and the hex digits that printf %s \"\$description\" | sha256sum prints"
    }
}
