@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.files

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolAdmission
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolsBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** The kit's tools as an adapter calls them: a failed call throws what the agent would turn into an error result. */
internal class Kit<C>(private val context: C, val register: ToolsBuilder<C>.() -> Unit) {
    private val tools = ToolsBuilder<C>().apply(register).buildManaged()

    val names: List<String> = tools.map { it.name }

    val schemas: List<JsonObject> = tools.map { it.parameters }

    fun description(tool: String): String = tools.single { it.name == tool }.description

    suspend fun call(tool: String, context: C = this.context, arguments: JsonObjectBuilder.() -> Unit = {}): String =
        tools.single { it.name == tool }.call(buildJsonObject(arguments), context)

    /** What a refused call says, without the code in front of it. */
    suspend fun refusal(tool: String, arguments: JsonObjectBuilder.() -> Unit = {}): String =
        assertFailsWith<ToolException> { call(tool, arguments = arguments) }.message.orEmpty().removePrefix("KAIT-E104: ")

    suspend fun list(path: String = "", glob: String? = null, depth: Int? = null): String = call("file_list") {
        put("path", path)
        if (glob != null) put("glob", glob)
        if (depth != null) put("depth", depth)
    }

    suspend fun read(path: String, fromLine: Long = 1): String = call("file_read") {
        put("path", path)
        put("fromLine", fromLine)
    }

    suspend fun search(pattern: String, path: String = "", glob: String? = null): String = call("file_search") {
        put("pattern", pattern)
        put("path", path)
        if (glob != null) put("glob", glob)
    }

    suspend fun write(path: String, content: String, overwrite: Boolean = false): String =
        call("file_write", arguments = writing(path, content, overwrite))

    suspend fun writeRefusal(path: String, content: String, overwrite: Boolean = false): String =
        refusal("file_write", writing(path, content, overwrite))

    suspend fun edit(path: String, oldText: String, newText: String): String =
        call("file_edit", arguments = editing(path, oldText, newText))

    suspend fun editRefusal(path: String, oldText: String, newText: String): String =
        refusal("file_edit", editing(path, oldText, newText))

    /** The idempotency key that a call declares. */
    suspend fun declaredKey(tool: String, arguments: String): String {
        val call = ToolsBuilder<C>().apply(register).build().single { it.name == tool }
        return assertIs<ToolAdmission.Admitted>(call.admit(Json.parseToJsonElement(arguments).jsonObject, context)).declaredIdempotencyKey.orEmpty()
    }

    private fun writing(path: String, content: String, overwrite: Boolean): JsonObjectBuilder.() -> Unit = {
        put("path", path)
        put("content", content)
        if (overwrite) put("overwrite", true)
    }

    private fun editing(path: String, oldText: String, newText: String): JsonObjectBuilder.() -> Unit = {
        put("path", path)
        put("oldText", oldText)
        put("newText", newText)
    }
}

internal fun kit(folder: Path): Kit<Unit> = Kit(Unit) { fileTools { folder } }

/** Writes the text file [name], and the folders it is in. */
internal fun Path.text(name: String, text: String): Path = resolve(name).also {
    it.parent.createDirectories()
    it.writeText(text)
}

/** Makes [name] a link to [target]; the test is skipped where the file system makes none. */
internal fun Path.link(name: String, target: Path): Path = try {
    Files.createSymbolicLink(resolve(name).also { it.parent.createDirectories() }, target)
} catch (e: IOException) {
    skipped("This file system makes no symbolic links: $e")
} catch (e: UnsupportedOperationException) {
    skipped("This file system makes no symbolic links: $e")
}

private fun skipped(why: String): Nothing {
    assumeTrue(false, why)
    throw IllegalStateException(why)
}

/** Every path below this folder with what is there, to compare a folder with itself later. */
internal fun Path.snapshot(): Map<String, String> = Files.walk(this).use { paths ->
    paths.sorted().toList().associate { path ->
        relativize(path).toString() to when {
            path.isSymbolicLink() -> "link to ${Files.readSymbolicLink(path)}"
            path.isDirectory() -> "folder"
            path.isRegularFile() -> path.readBytes().joinToString("") { "%02x".format(it) }
            else -> "other"
        }
    }
}

/** What an answer without a line begins with when something was left out; [many] is what was asked for. */
internal fun notKnown(many: String): String =
    "It is not known whether there are $many: 0 in what was looked at, but not everything was. Do not say that there are none: say what was left out."
