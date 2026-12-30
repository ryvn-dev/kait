@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.released.StoredRunsWriter
import dev.ryvn.kait.released.Worker
import dev.ryvn.kait.released.WorkerProcess
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files

/** A [Database] for one test, which processes of the released version and of this build can work on together. */
internal class WorkerDatabase(
    dialect: JdbcDialect,
    prefix: String = if (dialect == JdbcDialect.Sqlite) StoredRunsWriter.PREFIX else PostgresTestDatabase.uniqueName("kait_w") + "_",
) : AutoCloseable {
    val directory: File = Files.createTempDirectory("kait-workers").toFile()
    val sqliteFile: File = File(directory, "shared.db")
    val database: Database = Database(
        dialect,
        if (dialect == JdbcDialect.Sqlite) "jdbc:sqlite:${sqliteFile.path}" else PostgresTestDatabase.databaseUrl!!,
        prefix,
    )
    private val processes = mutableListOf<WorkerProcess>()

    fun process(build: Build, name: String, behindSeconds: Long = 0, mainClass: String = Worker::class.java.name): WorkerProcess =
        process(build.classpath, name, behindSeconds, mainClass)

    fun process(classpath: String, name: String, behindSeconds: Long = 0, mainClass: String = Worker::class.java.name): WorkerProcess =
        WorkerProcess(classpath, database, name, directory, behindSeconds, mainClass).also(processes::add)

    /** Processes to be killed one after the other, some of them always started ahead of the test that needs them. */
    fun victims(build: Build, mainClass: String = Worker::class.java.name): Iterator<WorkerProcess> = victims(build.classpath, mainClass)

    fun victims(classpath: String, mainClass: String): Iterator<WorkerProcess> = iterator {
        fun victim() = process(classpath, "victim", AN_HOUR, mainClass)
        val ready = ArrayDeque(List(STARTED_AHEAD) { victim() })
        while (true) {
            ready += victim()
            yield(ready.removeFirst())
        }
    }

    /** Replaces all there is in this database by the runs a released version stored in [release]. */
    fun restore(release: File) {
        dropAll()
        when (database.dialect) {
            JdbcDialect.Sqlite -> File(release, "sqlite.db").copyTo(sqliteFile)
            JdbcDialect.PostgreSql -> PostgresTestDatabase.execute(
                File(release, "postgresql.sql").readText().replace(StoredRunsWriter.PREFIX, database.prefix),
            )
        }
    }

    /** This build's store over this database, for a test that works on it in its own process. */
    fun store(): JdbcExecutionStore = JdbcExecutionStore(database.dataSource(), database.dialect, database.prefix)

    /**
     * Reads back the record of every run in this database and throws where one does not replay (KAIT-E228), as
     * `RunRecordsReplayExtension` does for the runs a test records in its own process. A record in format 1 must say the same
     * when it is read as format 2, as it is once this version adds an event to it.
     */
    fun replayEveryRecord() = runBlocking {
        val store = store()
        val runs = database.rows("SELECT run_id FROM ${database.prefix}runs").map { it.single()!! }
        check(runs.isNotEmpty()) { "This database holds no run." }
        for (run in runs) {
            val record = store.runRecord(run)
            if (record["format"] != JsonPrimitive(1)) continue
            val later = JsonObject(record + mapOf("format" to JsonPrimitive(2), "table" to JsonPrimitive(2)))
            for (live in everyLiveness) {
                check(replayRunRecord(run, record).summary(live) == replayRunRecord(run, later).summary(live)) {
                    "The record of run '$run' says something else when it is read as format 2: $record"
                }
            }
        }
    }

    private fun dropAll() = when (database.dialect) {
        JdbcDialect.Sqlite -> listOf("", "-journal", "-wal", "-shm").forEach { File(sqliteFile.path + it).delete() }
        JdbcDialect.PostgreSql -> PostgresTestDatabase.dropTables(*Database.allTables.map { database.prefix + it }.toTypedArray())
    }

    override fun close() {
        try {
            processes.forEach { it.close() }
        } finally {
            dropAll()
            directory.deleteRecursively()
        }
    }

    private companion object {
        const val STARTED_AHEAD = 3

        val everyLiveness = listOf(false, true).let { flags ->
            flags.flatMap { lease ->
                flags.flatMap { step ->
                    flags.flatMap { waits -> flags.map { RecordLiveness(lease, step, waits, runFinished = it) } }
                }
            }
        }

        /** How far behind a victim's clock is, in seconds, so that the lease of the step it started is over. */
        const val AN_HOUR = 3_600L
    }
}

/** The directories of `src/test/resources/released`, one per released version, with what `writeStoredRuns` wrote. */
internal object ReleasedRuns {
    val all: List<File> = File(checkNotNull(javaClass.getResource("/released")).toURI()).listFiles(File::isDirectory)!!.sortedBy { it.name }

    fun of(version: String): File = all.single { it.name == version }
}

/**
 * A released version whose processes the tests run beside this build on tables of the same version, named by its entry in
 * gradle/libs.versions.toml.
 */
internal enum class ReleaseBeside(private val classpathProperty: String, val leasesEveryTurn: Boolean) {
    /** `kait-released-earlier`, 0.3.0-alpha.1, which leases only the turns of an agent with child agents. */
    Earlier("kait.released.earlier.classpath", leasesEveryTurn = false),

    /** `kait-released`, the newest release. */
    Newest("kait.released.newest.classpath", leasesEveryTurn = true),
    ;

    val classpath: String get() = File(System.getProperty(classpathProperty)).readText()
}

/**
 * Whose jars a worker process runs on, and the newest format of a stored turn those read and write. Released is
 * `kait-upgraded-from` in gradle/libs.versions.toml.
 */
internal enum class Build(val turnFormat: Int) {
    Released(turnFormat = 5),
    Current(turnFormat = 6),
    ;

    val classpath: String
        get() = when (this) {
            Released -> File(System.getProperty("kait.released.classpath")).readText()
            Current -> System.getProperty("java.class.path")
        }
}
