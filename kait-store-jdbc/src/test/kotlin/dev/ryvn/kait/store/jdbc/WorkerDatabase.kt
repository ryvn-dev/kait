@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.released.Worker
import dev.ryvn.kait.released.WorkerProcess
import java.io.File
import java.nio.file.Files

/** A [Database] for one test, which processes of the released version and of this build can work on together. */
internal class WorkerDatabase(dialect: JdbcDialect, prefix: String = PostgresTestDatabase.uniqueName("kait_w") + "_") : AutoCloseable {
    val directory: File = Files.createTempDirectory("kait-workers").toFile()
    val sqliteFile: File = File(directory, "shared.db")
    val database: Database = Database(
        dialect,
        if (dialect == JdbcDialect.Sqlite) "jdbc:sqlite:${sqliteFile.path}" else PostgresTestDatabase.databaseUrl!!,
        prefix,
    )
    private val processes = mutableListOf<WorkerProcess>()

    fun process(build: Build, name: String, behindSeconds: Long = 0, mainClass: String = Worker::class.java.name): WorkerProcess =
        WorkerProcess(build.classpath, database, name, directory, behindSeconds, mainClass).also(processes::add)

    /** Processes to be killed one after the other, some of them always started ahead of the test that needs them. */
    fun victims(build: Build, mainClass: String = Worker::class.java.name): Iterator<WorkerProcess> = iterator {
        fun victim() = process(build, "victim", AN_HOUR, mainClass)
        val ready = ArrayDeque(List(STARTED_AHEAD) { victim() })
        while (true) {
            ready += victim()
            yield(ready.removeFirst())
        }
    }

    override fun close() {
        try {
            processes.forEach { it.close() }
        } finally {
            if (database.dialect == JdbcDialect.PostgreSql) {
                PostgresTestDatabase.dropTables(*Database.allTables.map { database.prefix + it }.toTypedArray())
            }
            directory.deleteRecursively()
        }
    }

    private companion object {
        const val STARTED_AHEAD = 3

        /** How far behind a victim's clock is, in seconds, so that the lease of the step it started is over. */
        const val AN_HOUR = 3_600L
    }
}

/** Whose jars a worker process runs on, and the newest format of a stored turn those read and write. */
internal enum class Build(val turnFormat: Int) {
    Released(turnFormat = 5),
    Current(turnFormat = 5),
    ;

    val classpath: String
        get() = when (this) {
            Released -> File(System.getProperty("kait.released.classpath")).readText()
            Current -> System.getProperty("java.class.path")
        }
}
