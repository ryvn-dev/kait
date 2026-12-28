@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.chart

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openFile
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.tools.code.CodeSandbox
import dev.ryvn.kait.tools.code.codeTools
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.time.Duration.Companion.seconds

/** Built from this example's Dockerfile; the README has the command. */
const val CHART_IMAGE = "kait-code-chart:1"

/** What a model would write. The Agg backend draws into a file and needs no display. */
val PLOT_PROGRAM = """
    import csv
    import os

    os.environ["OPENBLAS_NUM_THREADS"] = "1"  # one thread per processor could pass the limit on processes

    import matplotlib

    matplotlib.use("Agg")
    import matplotlib.pyplot as plt

    with open("/work/in/sales.csv", newline="") as sheet:
        rows = list(csv.DictReader(sheet))

    figure, axes = plt.subplots(figsize=(6, 4), dpi=100)
    axes.bar([row["region"] for row in rows], [float(row["amount"]) for row in rows])
    axes.set_title("Sales by region")
    axes.set_ylabel("Amount")
    figure.tight_layout()
    figure.savefig("/work/out/chart.png")
    print(f"{len(rows)} rows plotted")
""".trimIndent()

/** The first start of the plotting library in a container builds its font cache, so a run gets more than the default time. */
fun chartSandbox(results: Path = Path.of(System.getProperty("java.io.tmpdir"), "kait-code-chart")): CodeSandbox =
    CodeSandbox.docker(image = CHART_IMAGE, timeout = 60.seconds, results = results)

/** An agent whose programs find [sheet] in `/work/in`; each file a program returns is kept for the run and is in the answer's `files`. */
fun chartAgent(chatModel: ChatModel, sandbox: CodeSandbox, sheet: Path): SimpleAgent = createAgent {
    model = chatModel
    systemPrompt = "You turn the CSV file in /work/in into a chart with matplotlib. Write the chart to /work/out as a PNG."
    tools {
        codeTools(sandbox) { listOf(sheet) }
    }
}

/** Plays the model's part, so the example needs no key. */
fun scriptedModel(): FakeModel = FakeModel.ofSteps(
    FakeStep.toolCall("run_python", buildJsonObject { put("code", PLOT_PROGRAM) }),
    FakeStep.reply("The chart shows the sales of each region."),
)

/** The rows this example ships, as a file in [directory]. */
fun sampleSheet(directory: Path): Path {
    val rows = checkNotNull(object {}.javaClass.getResource("/sales.csv")) { "sales.csv is not on the class path" }
    return directory.resolve("sales.csv").apply { writeBytes(rows.readBytes()) }
}

suspend fun main() {
    val directory = Files.createTempDirectory("code-chart")
    val charts = directory.resolve("charts").createDirectories()
    chartSandbox().use { sandbox ->
        val agent = chartAgent(scriptedModel(), sandbox, sampleSheet(directory))
        val answer = agent.invoke("Chart the sales of each region.")
        for (file in answer.files) {
            // The name comes from the program, reduced by the module to letters, digits and `._-`.
            val chart = charts.resolve(file.name)
            agent.openFile(answer.runId, file.id, owner = null)?.use { Files.copy(it, chart, REPLACE_EXISTING) }
            println("${file.mediaType}, ${file.bytes} bytes: $chart")
        }
        println(answer.text)
    }
}
