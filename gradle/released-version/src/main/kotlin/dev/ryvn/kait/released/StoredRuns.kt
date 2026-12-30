@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.released

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.store.jdbc.JdbcDialect
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files

/**
 * A run left where [leave] leaves it, whose stored state is then in [phase]. A null [errand] is a run scope, whose
 * state is the caller's own and has no phase.
 */
class StoredRun(val run: String, val errand: Errand?, val phase: String?, private val leave: Writing.() -> Unit) {

    fun write(writing: Writing) = writing.leave()
}

/**
 * Continues [run] as its application would after a restart: the same call again, with every open approval given. When
 * that finds a write that may have landed, the write is recorded as found and the run continued once more. The answers
 * of all calls, in order. A null [errand] continues a run scope.
 */
fun goOn(worker: Commanded, run: String, errand: Errand?): List<JsonObject> {
    fun call(): JsonObject {
        if (errand == null) return worker.ask("scope", run)
        val open = worker.ask("pending", run, "errand" to errand)["pending"]?.jsonArray.orEmpty()
        return worker.ask("resume", run, "errand" to errand, "approve" to open.map { it.jsonObject.getValue("approvalId").jsonPrimitive.content })
    }

    val first = call()
    if (first["reason"]?.jsonPrimitive?.contentOrNull != "StepOutcomeUnknown") return listOf(first)
    return listOf(first, worker.must("reconcile", run, "found" to "found"), call())
}

/**
 * How a [StoredRun] is brought about in [database]: calls to [living], and processes from [dying] that are killed at a
 * named place and keep the lease of their run.
 */
class Writing(
    private val run: StoredRunName,
    private val database: Database,
    private val living: WorkerProcess,
    private val dying: () -> WorkerProcess,
) {

    fun start(): List<String> = approvalIds(living.must("start", run.id, "errand" to run.errand))

    fun decide(answer: String, approvalId: String) {
        living.must("decide", run.id, "errand" to run.errand, answer to listOf(approvalId))
    }

    fun resume(answer: String, approvalIds: List<String>) {
        living.must("resume", run.id, "errand" to run.errand, answer to approvalIds)
    }

    /** The lease a killed process held of this run is over, without which nobody else can finish the run. */
    fun leaseRunsOut() {
        database.endLease(run.id)
    }

    fun finish() {
        living.must("finish", run.id, "evenWithStartedSteps" to true)
    }

    fun scope() {
        living.must("scope", run.id)
    }

    fun dieInStart(place: String) = dying().use { it.killAt(place, "start", run.id, "errand" to run.errand) }

    fun dieInScope(place: String) = dying().use { it.killAt(place, "scope", run.id) }

    fun dieInResume(place: String, approve: List<String>) =
        dying().use { it.killAt(place, "resume", run.id, "errand" to run.errand, "approve" to approve) }

    private fun approvalIds(answer: JsonObject): List<String> =
        answer["pending"]?.jsonArray.orEmpty().map { it.jsonObject.getValue("approvalId").jsonPrimitive.content }
}

class StoredRunName(val id: String, val errand: Errand?)

/** Every phase a stored turn can be in, and two run scopes. */
val storedRuns: List<StoredRun> = listOf(
    StoredRun("started", Errand.Note, "started") { dieInStart("saved started") },
    StoredRun("model-first-request", Errand.Note, "model") { dieInStart("model 1") },
    StoredRun("model-after-write", Errand.Note, "model") { dieInStart("model 2") },
    StoredRun("tools-none-started", Errand.Notes, "tools") { dieInStart("saved tools") },
    StoredRun("tools-write-in-flight", Errand.Note, "tools") { dieInStart("after a") },
    StoredRun("tools-one-of-two-done", Errand.Notes, "tools") { dieInStart("step ended 1") },
    StoredRun("committing", Errand.Note, "committing") { dieInStart("conversation unsaved") },
    StoredRun("committing-history-saved", Errand.Note, "committing") { dieInStart("conversation saved") },
    StoredRun("committing-cleanup", Errand.Note, "committing") { dieInStart("answer accepted") },
    StoredRun("paused", Errand.Payment, "tools") { start() },
    StoredRun("paused-two-pending", Errand.Payments, "tools") { start() },
    StoredRun("paused-one-approved", Errand.Payments, "tools") { decide("approve", start().first()) },
    StoredRun("paused-one-rejected", Errand.Payments, "tools") { decide("reject", start().first()) },
    StoredRun("paused-all-approved", Errand.Payment, "tools") { decide("approve", start().single()) },
    StoredRun("resumed-write-in-flight", Errand.Payment, "tools") { dieInResume("after a", start()) },
    StoredRun("child-model", Errand.DelegatedNote, "tools") { dieInStart("model 2") },
    StoredRun("child-write-in-flight", Errand.DelegatedNote, "tools") { dieInStart("after a") },
    StoredRun("child-write-done", Errand.DelegatedNote, "tools") { dieInStart("step ended 1") },
    StoredRun("child-returned", Errand.DelegatedNote, "model") { dieInStart("model 4") },
    StoredRun("child-paused", Errand.DelegatedPayment, "tools") { start() },
    StoredRun("child-approved", Errand.DelegatedPayment, "tools") { decide("approve", start().single()) },
    StoredRun("finished", Errand.Note, "finished") { start() },
    StoredRun("finished-approved", Errand.Payments, "finished") { resume("approve", start()) },
    StoredRun("finished-rejected", Errand.Payment, "finished") { resume("reject", start()) },
    StoredRun("finished-delegated", Errand.DelegatedPayment, "finished") { resume("approve", start()) },
    StoredRun("abandoned-paused", Errand.Payment, "abandoned") { start(); finish() },
    StoredRun("abandoned-write-in-flight", Errand.Note, "abandoned") { dieInStart("after a"); leaseRunsOut(); finish() },
    StoredRun("scope-step-done", null, null) { scope() },
    StoredRun("scope-step-in-flight", null, null) { dieInScope("after a") },
)

/**
 * Has the released version write [storedRuns] into a database, keeps the database as it left it, and beside it what
 * that same version then read of each run (`view`) and what came of continuing it (`resumed`, `story`).
 */
class StoredRunsWriter(private val classpath: String, private val version: String, private val directory: File) {

    fun writeSqlite() {
        val scratch = Files.createTempDirectory("kait-released").toFile()
        try {
            val file = File(scratch, "sqlite.db")
            write("sqlite", Database(JdbcDialect.Sqlite, "jdbc:sqlite:${file.path}", PREFIX), scratch) {
                file.copyTo(File(directory, "sqlite.db"), overwrite = true)
            }
        } finally {
            scratch.deleteRecursively()
        }
    }

    fun writePostgres(url: String) {
        val scratch = Files.createTempDirectory("kait-released").toFile()
        val database = Database(JdbcDialect.PostgreSql, url, PREFIX)
        try {
            dropTables(database)
            write("postgresql", database, scratch) { File(directory, "postgresql.sql").writeText(dump(url)) }
        } finally {
            dropTables(database)
            scratch.deleteRecursively()
        }
    }

    private fun write(name: String, database: Database, scratch: File, keep: () -> Unit) {
        directory.mkdirs()
        fun worker(role: String, behindSeconds: Long) = WorkerProcess(classpath, database, role, scratch, behindSeconds)
        worker("writer", AN_HOUR).use { writer ->
            writer.must("createSchema")
            writer.must("createOutside")
            for (stored in storedRuns) {
                stored.write(Writing(StoredRunName(stored.run, stored.errand), database, writer) { worker("dying", AN_HOUR) })
            }
        }
        keep()
        database.endLeases()
        val runs = worker("reader", 0).use { reader ->
            val views = storedRuns.associateWith { reader.ask("view", it.run) }
            views.forEach { (stored, view) -> check(phaseOf(view) == stored.phase) { "${stored.run} was left in phase ${phaseOf(view)}, not ${stored.phase}." } }
            storedRuns.map { stored ->
                val resumed = goOn(reader, stored.run, stored.errand)
                buildJsonObject {
                    put("run", stored.run)
                    put("errand", stored.errand?.name)
                    put("phase", stored.phase)
                    put("view", views.getValue(stored))
                    put("resumed", JsonArray(resumed))
                    put("story", reader.ask("story", stored.run))
                }
            }
        }
        val lines = runs.joinToString(",\n")
        File(directory, "$name.json").writeText("{\"writtenBy\":\"$version\",\"runs\":[\n$lines\n]}\n")
        println("$name: ${runs.size} runs written, read and resumed by $version in $directory")
    }

    private fun phaseOf(view: JsonObject): String? =
        (view.getValue("run").jsonObject.getValue("state") as? JsonObject)?.get("phase")?.jsonPrimitive?.contentOrNull

    private fun dump(url: String): String {
        val process = ProcessBuilder(
            "pg_dump", "--no-owner", "--no-privileges", "--inserts", "--table=$PREFIX*", "--dbname=${url.removePrefix("jdbc:")}",
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val text = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "pg_dump failed with exit code ${process.exitValue()}. It must be on the PATH and no older than the server." }
        // Lines for psql alone, and settings of the session that would load the dump.
        val dropped = listOf("\\", "--", "SET ", "SELECT pg_catalog.set_config")
        // A column option that some servers (17.12) set by themselves; one that does not know it would refuse the dump.
        val ofTheServer = " SET (pg_attver="
        return text.lineSequence().filterNot { line -> line.isBlank() || dropped.any(line::startsWith) || ofTheServer in line }
            .joinToString("\n", postfix = "\n")
    }

    private fun dropTables(database: Database) = Database.allTables.forEach { database.update("DROP TABLE IF EXISTS $PREFIX$it") }

    companion object {
        /** The prefix of the stored tables; a test that loads them beside others puts its own in its place. */
        const val PREFIX: String = "released_"

        /** How far behind the killed processes' clocks are, so that what they were doing is over when it is read. */
        private const val AN_HOUR = 3_600L

        /** [args]: the directory to write to and the version that writes. */
        @JvmStatic
        fun main(args: Array<String>) {
            val writer = StoredRunsWriter(System.getProperty("java.class.path"), args[1], File(args[0]))
            writer.writeSqlite()
            System.getenv("KAIT_TEST_POSTGRES_URL")?.takeIf { it.isNotBlank() }?.let(writer::writePostgres)
                ?: println("KAIT_TEST_POSTGRES_URL is not set: the PostgreSQL files stay as they are.")
        }
    }
}
