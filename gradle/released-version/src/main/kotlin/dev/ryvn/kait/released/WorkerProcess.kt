@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.released

import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** What takes a [Worker]'s commands: the worker itself, or the process it runs in. */
interface Commanded {
    fun handle(command: JsonObject): JsonObject

    fun ask(what: String, run: String = "", vararg fields: Pair<String, Any?>): JsonObject = handle(command(what, run, *fields))

    /** [ask] for what must not be refused. */
    fun must(what: String, run: String = "", vararg fields: Pair<String, Any?>): JsonObject =
        ask(what, run, *fields).also { check("refused" !in it) { "'$what' of run '$run' was refused: $it" } }
}

internal fun command(what: String, run: String, vararg fields: Pair<String, Any?>): JsonObject = buildJsonObject {
    put("do", what)
    put("run", run)
    for ((key, value) in fields) when (value) {
        null -> put(key, JsonNull)
        is Boolean -> put(key, value)
        is List<*> -> put(key, JsonArray(value.map { JsonPrimitive(it.toString()) }))
        else -> put(key, value.toString())
    }
}

/**
 * A [Worker] in a JVM of its own, on [classpath]. Its answers are awaited, never polled for, and at most
 * [ANSWER_SECONDS]; [kill] ends it as a crash does, and [close] ends it whatever it is doing.
 */
class WorkerProcess(
    classpath: String,
    private val database: Database,
    private val name: String,
    directory: File,
    behindSeconds: Long = 0,
    mainClass: String = Worker::class.java.name,
) : Commanded, AutoCloseable {
    private val log = File.createTempFile("$name-", ".log", directory)
    private val process: Process = ProcessBuilder(
        File(System.getProperty("java.home"), "bin/java").path, "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-Xmx256m",
        "-cp", classpath, mainClass, database.dialect.name, database.prefix, name, behindSeconds.toString(),
    ).redirectError(log).also { it.environment()[Worker.URL_VARIABLE] = database.url }.start()
    private val answers = LinkedBlockingQueue<String>()
    private val commands = process.outputStream.bufferedWriter()

    init {
        thread(isDaemon = true, name = "answers of $name") {
            process.inputStream.bufferedReader().forEachLine(answers::put)
            answers.put(ENDED)
        }
    }

    override fun handle(command: JsonObject): JsonObject {
        send(command)
        return answer()
    }

    fun send(what: String, run: String = "", vararg fields: Pair<String, Any?>) = send(command(what, run, *fields))

    private fun send(command: JsonObject) {
        try {
            commands.write("$command\n")
            commands.flush()
        } catch (gone: IOException) {
            throw IllegalStateException("Worker $name takes no more commands.\n${log()}", gone)
        }
    }

    fun answer(): JsonObject {
        val line = answers.poll(ANSWER_SECONDS, TimeUnit.SECONDS) ?: error("Worker $name did not answer within $ANSWER_SECONDS s.\n${log()}")
        check(line != ENDED) { "Worker $name ended with exit code ${process.waitFor()} instead of answering.\n${log()}" }
        return Json.parseToJsonElement(line).jsonObject
    }

    /** Sends a command that reaches [place] and never ends, waits until it did, and kills the process there. */
    fun killAt(place: String, what: String, run: String, vararg fields: Pair<String, Any?>) {
        val answer = ask(what, run, *fields, "stop" to place)
        check(answer["stopped"]?.jsonPrimitive?.contentOrNull == place) { "Worker $name never came to '$place': $answer\n${log()}" }
        kill()
    }

    fun kill() {
        process.destroyForcibly()
        check(process.waitFor(EXIT_SECONDS, TimeUnit.SECONDS)) { "Worker $name is still alive $EXIT_SECONDS s after it was killed." }
    }

    override fun close() {
        try {
            commands.close()
        } catch (alreadyGone: IOException) {
            // A killed process closed its end of the pipe.
        }
        if (!process.waitFor(EXIT_SECONDS, TimeUnit.SECONDS)) kill()
    }

    fun log(): String = "Log of $name:\n${log.readText()}"

    private companion object {
        const val ANSWER_SECONDS = 90L
        const val EXIT_SECONDS = 30L
        const val ENDED = ""
    }
}
