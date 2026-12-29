@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.notes

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.tools.files.FileChange
import dev.ryvn.kait.tools.files.fileTools
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Who asks, and the folder of their team; the application sets both, the model neither. */
class Member(val name: String, val folder: Path)

fun notesAgent(chatModel: ChatModel): Agent<Member> = createAgent<Member> {
    model = chatModel
    systemPrompt = "You keep the meeting notes of a team. Read a file before you change it."
    tools {
        fileTools(allowWrite = ::onlyNotes) { member -> member.folder }
    }
}

/** Notes are Markdown files. A new one may be written and one that is there edited, but none is replaced as a whole. */
suspend fun onlyNotes(change: FileChange, member: Member): ToolDecision = when {
    !change.path.endsWith(".md") -> ToolDecision.Deny("only Markdown files can be written here")
    change.kind == FileChange.Kind.Create || change.kind == FileChange.Kind.Edit -> {
        println("${member.name}: ${change.kind} ${change.path}, ${change.bytes} bytes")
        ToolDecision.Allow
    }
    else -> ToolDecision.Deny("notes are edited, not replaced as a whole")
}

/** The notes to start from, when the folder has none. */
fun Path.withFirstNotes(): Path = apply {
    if (resolve("decisions.md").exists()) return this
    resolve("meetings").createDirectories()
    resolve("decisions.md").writeText("# Decisions\n\n- Monday: we rent the hall.\n")
    resolve("meetings/tuesday.md").writeText("# Tuesday\n\nWe agreed that Ann orders the chairs.\n")
}

fun modelFromEnvironment(): ChatModel {
    val apiKey = ApiKey.fromEnv()
    if (apiKey != null) {
        return openAi(
            model = System.getenv("OPENAI_MODEL")?.takeIf { it.isNotBlank() } ?: "gpt-6-luna",
            apiKey = apiKey,
            reasoningEffort = "none",
        )
    }
    println("OPENAI_API_KEY is not set: using a scripted FakeModel.")
    return scriptedModel()
}

fun scriptedModel(): FakeModel = FakeModel.ofSteps(
    FakeStep.toolCall("file_search", buildJsonObject { put("pattern", "agreed") }),
    FakeStep.toolCall("file_read", buildJsonObject { put("path", "decisions.md") }),
    FakeStep.toolCall("file_edit", buildJsonObject {
        put("path", "decisions.md")
        put("oldText", "- Monday: we rent the hall.\n")
        put("newText", "- Monday: we rent the hall.\n- Tuesday: Ann orders the chairs.\n")
    }),
    FakeStep.reply("I added Tuesday's decision: Ann orders the chairs."),
)

suspend fun main(args: Array<String>) {
    val folder = (args.firstOrNull()?.let(Path::of) ?: createTempDirectory("meeting-notes")).withFirstNotes()
    val agent = notesAgent(modelFromEnvironment())
    val answer = agent.invoke("Add what we agreed on Tuesday to the decisions.", context = Member("ann", folder))
    println(answer.text)
    println(folder.resolve("decisions.md").readText())
}
