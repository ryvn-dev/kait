@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.sheets

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.tools.sheets.SheetFile
import dev.ryvn.kait.tools.sheets.SheetImport
import dev.ryvn.kait.tools.sheets.sheetTools
import dev.ryvn.kait.tools.sql.ReadOnlyDatabase
import dev.ryvn.kait.tools.sql.sqlTools
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Who is asking; the application knows it from the sign-in, never from the message. */
class Caller(val user: String)

/** Keeps the last upload of each user as the file itself and as a database made of it. */
class Uploads(private val directory: Path) {
    class Stored(val sheets: SheetFile, val database: ReadOnlyDatabase)

    private val byUser = ConcurrentHashMap<String, Stored>()

    /** Stores [upload] for [caller]. When it throws, the caller's earlier upload stays in use. */
    suspend fun store(caller: Caller, upload: Path): List<SheetImport> {
        val sheets = SheetFile.open(upload, maxBytes = 10_000_000)
        val database = directory.resolve("${UUID.randomUUID()}.db")
        val imports = sheets.importTo(database)
        byUser[caller.user] = Stored(sheets, ReadOnlyDatabase.sqlite(database))
        return imports
    }

    fun of(caller: Caller): Stored = byUser[caller.user] ?: throw ToolException("uploads", "The user has uploaded no file yet.")
}

fun sheetChat(chatModel: ChatModel, uploads: Uploads): Agent<Caller> = createAgent<Caller> {
    model = chatModel
    systemPrompt = "Answer questions about the file the user uploaded. Look at it with the sheet tools. Use sql_query on " +
        "the same data for anything that filters, joins or adds up; names there have _ in place of spaces and signs."
    tools {
        sheetTools { caller -> uploads.of(caller).sheets }
        sqlTools { caller -> uploads.of(caller).database }
    }
}

private fun modelFromEnvironment(): ChatModel {
    val apiKey = ApiKey.fromEnv()
    if (apiKey != null) {
        return openAi(model = System.getenv("OPENAI_MODEL")?.takeIf { it.isNotBlank() } ?: "gpt-6-luna", apiKey = apiKey, reasoningEffort = "none")
    }
    println("OPENAI_API_KEY is not set: using a scripted FakeModel.")
    return FakeModel.ofSteps(
        FakeStep.toolCall("sheet_describe", """{"sheet":"data"}"""),
        FakeStep.toolCall("sql_query", """{"sql":"SELECT region, sum(amount) AS total FROM data GROUP BY region ORDER BY total DESC"}"""),
        FakeStep.reply("South sold the most: 20."),
    )
}

suspend fun main() {
    val directory = Files.createTempDirectory("sheet-chat")
    val upload = Files.writeString(directory.resolve("sales.csv"), "region,amount\nNorth,10.5\nSouth,20\nNorth,5\n")
    val uploads = Uploads(directory)
    val caller = Caller("ann")
    println(uploads.store(caller, upload))
    println(sheetChat(modelFromEnvironment(), uploads).invoke("Which region sold the most?", context = caller).text)
}
