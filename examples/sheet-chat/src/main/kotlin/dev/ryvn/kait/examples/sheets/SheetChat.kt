@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.sheets

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openFile
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.tools.code.CodeSandbox
import dev.ryvn.kait.tools.code.codeTools
import dev.ryvn.kait.tools.sheets.SheetFile
import dev.ryvn.kait.tools.sheets.SheetImport
import dev.ryvn.kait.tools.sheets.sheetTools
import dev.ryvn.kait.tools.sql.ReadOnlyDatabase
import dev.ryvn.kait.tools.sql.sqlTools
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.sqlite.SQLiteDataSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

/** Who is asking; the application knows it from the sign-in, never from the message. */
class Caller(val user: String) {
    /** The owner of this caller's turns; one fixed tenant, as this example has no second one. */
    val owner: TurnOwner get() = TurnOwner(user, tenant = "sheet-chat")
}

/**
 * Keeps the last upload of each user in [directory], as the file itself and as a database made of it. Nothing is held in
 * memory alone: a second `Uploads` over the same directory, as a new process has it, finds every upload that [store]
 * returned for.
 */
class Uploads(private val directory: Path) {
    class Stored(val sheets: SheetFile, val database: ReadOnlyDatabase, val rows: Path)

    private val opened = ConcurrentHashMap<Path, Stored>()

    /** Stores [upload] for [caller]. When it throws, the caller's earlier upload stays in use. */
    suspend fun store(caller: Caller, upload: Path): List<SheetImport> {
        val (folder, imports) = import(caller, upload)
        publish(caller, folder)
        return imports
    }

    /** The file and its database in a folder of their own, which nothing names yet. */
    internal suspend fun import(caller: Caller, upload: Path): Pair<Path, List<SheetImport>> {
        val folder = Files.createDirectories(home(caller).resolve(UUID.randomUUID().toString()))
        try {
            val file = Files.copy(upload, folder.resolve(FILE))
            return folder to SheetFile.open(file, maxBytes = 10_000_000).importTo(folder.resolve(ROWS))
        } catch (failure: Throwable) {
            folder.toFile().deleteRecursively()
            throw failure
        }
    }

    /** One atomic move makes [folder] the caller's upload; a process that stops before it leaves the earlier one in use. */
    private fun publish(caller: Caller, folder: Path) {
        val home = home(caller)
        val next = Files.writeString(home.resolve("$CURRENT.next"), folder.fileName.toString())
        Files.move(next, home.resolve(CURRENT), ATOMIC_MOVE, REPLACE_EXISTING)
        // Folders of earlier uploads and of imports that were cut; a request that still reads one of them fails and is asked again.
        home.toFile().listFiles { entry -> entry.isDirectory && entry.name != folder.fileName.toString() }?.forEach { it.deleteRecursively() }
    }

    fun of(caller: Caller): Stored {
        val current = home(caller).resolve(CURRENT)
        if (!Files.exists(current)) throw ToolException("uploads", "The user has uploaded no file yet.")
        val folder = home(caller).resolve(Files.readString(current))
        return opened.computeIfAbsent(folder) {
            Stored(SheetFile.open(it.resolve(FILE), maxBytes = 10_000_000), ReadOnlyDatabase.sqlite(it.resolve(ROWS)), it.resolve(ROWS))
        }
    }

    /** A user name is never a path: the folder is named by its SHA-256. */
    private fun home(caller: Caller): Path =
        directory.resolve(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(caller.user.toByteArray())))

    private companion object {
        const val FILE = "upload"
        const val ROWS = "rows.db"
        const val CURRENT = "current"
    }
}

/**
 * With a [sandbox] the model can also run a program on a copy of the caller's database, to draw a chart; the files it writes
 * are in the answer's `files`. A turn started with an owner needs [runs]; with a database behind it the turns and those files outlive this process.
 */
fun sheetChat(chatModel: ChatModel, uploads: Uploads, sandbox: CodeSandbox? = null, runs: ExecutionStore? = null): Agent<Caller> =
    createAgent<Caller> {
        model = chatModel
        systemPrompt = "Answer questions about the file the user uploaded. Look at it with the sheet tools. Use sql_query on " +
            "the same data for anything that filters, joins or adds up; names there have _ in place of spaces and signs." +
            if (sandbox == null) "" else " For a chart, run a program that reads the same tables from /work/in/rows.db with sqlite3 and writes a PNG to /work/out."
        executionStore = runs
        tools {
            sheetTools { caller -> uploads.of(caller).sheets }
            sqlTools { caller -> uploads.of(caller).database }
            if (sandbox != null) codeTools(sandbox) { caller -> listOf(uploads.of(caller).rows) }
        }
    }

/** Built from the Dockerfile of `examples/code-chart`; that example's README has the command. */
const val CHART_IMAGE = "kait-code-chart:1"

const val TOTALS = "SELECT region, sum(amount) AS total FROM data GROUP BY region ORDER BY total DESC"

/** What a model would write: the query that answered the question, run again on the copy, and drawn. */
val CHART_PROGRAM = """
    import os
    import sqlite3

    os.environ["OPENBLAS_NUM_THREADS"] = "1"  # one thread per processor could pass the limit on processes

    import matplotlib

    matplotlib.use("Agg")
    import matplotlib.pyplot as plt

    rows = sqlite3.connect("file:/work/in/rows.db?mode=ro", uri=True).execute("$TOTALS").fetchall()

    figure, axes = plt.subplots(figsize=(6, 4), dpi=100)
    axes.bar([region for region, _ in rows], [total for _, total in rows])
    axes.set_title("Sales by region")
    figure.tight_layout()
    figure.savefig("/work/out/chart.png")
    print(f"{len(rows)} rows plotted")
""".trimIndent()

/** Plays the model's part, so the example needs no key; with [chart] it also writes the program. */
fun scriptedModel(chart: Boolean): FakeModel = FakeModel.ofSteps(
    *listOfNotNull(
        FakeStep.toolCall("sheet_describe", """{"sheet":"data"}"""),
        FakeStep.toolCall("sql_query", buildJsonObject { put("sql", TOTALS) }),
        if (chart) FakeStep.toolCall("run_python", buildJsonObject { put("code", CHART_PROGRAM) }) else null,
        FakeStep.reply("South sold the most: 20."),
    ).toTypedArray(),
)

private fun modelFromEnvironment(chart: Boolean): ChatModel {
    val apiKey = ApiKey.fromEnv()
    if (apiKey != null) {
        return openAi(model = System.getenv("OPENAI_MODEL")?.takeIf { it.isNotBlank() } ?: "gpt-6-luna", apiKey = apiKey, reasoningEffort = "none")
    }
    println("OPENAI_API_KEY is not set: using a scripted FakeModel.")
    return scriptedModel(chart)
}

/** A sandbox for charts, or null with the reason printed: the questions are answered without one. */
private fun chartSandbox(results: Path): CodeSandbox? = try {
    CodeSandbox.docker(image = CHART_IMAGE, timeout = 60.seconds, results = results)
} catch (missing: KaitConfigurationException) {
    println("No charts: ${missing.message}")
    null
}

suspend fun main() {
    val directory = Files.createTempDirectory("sheet-chat")
    val upload = Files.writeString(directory.resolve("sales.csv"), "region,amount\nNorth,10.5\nSouth,20\nNorth,5\n")
    val uploads = Uploads(Files.createDirectory(directory.resolve("uploads")))
    val runs = JdbcExecutionStore(SQLiteDataSource().apply { url = "jdbc:sqlite:${directory.resolve("runs.db")}" }, JdbcDialect.Sqlite)
    runs.createSchema()
    val caller = Caller("ann")
    println(uploads.store(caller, upload))
    val sandbox = chartSandbox(directory.resolve("results"))
    try {
        val chat = sheetChat(modelFromEnvironment(chart = sandbox != null), uploads, sandbox, runs)
        val runId = UUID.randomUUID().toString()
        val turn = chat.start("Which region sold the most? Draw a chart of it.", caller, runId, owner = caller.owner) as Turn.Completed
        println(turn.result.text)
        for (file in turn.result.files) {
            // The name comes from the program, reduced by the code tool to letters, digits and `._-`.
            val saved = directory.resolve(file.name)
            chat.openFile(runId, file.id, caller.owner)?.use { Files.copy(it, saved, REPLACE_EXISTING) }
            println("${file.mediaType}, ${file.bytes} bytes: $saved")
        }
    } finally {
        sandbox?.close()
    }
}
