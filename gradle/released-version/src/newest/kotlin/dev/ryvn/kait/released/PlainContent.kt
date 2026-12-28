@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.released

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.Message
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.security.MessageDigest
import java.time.Instant

/**
 * Writes a run with a value in every column of content, and reads back the three that hold text or bytes of the
 * application as they are: a note, the whole text of a cut output and a file. As the main class of a process it does so
 * with the store of the version on that process's class path.
 */
object PlainContent {
    const val APPROVAL: String = "a1"
    val step: StepKey = StepKey("read", 1)

    suspend fun write(store: JdbcExecutionStore, database: Database, run: String, note: String, text: String) {
        ask(store, run)
        var version = store.loadRun(run)!!.run.version
        store.decideApproval(run, APPROVAL, true, "ann", note, buildJsonObject { put("item", note) })
        version = store.startStep(run, step, buildJsonObject { put("arguments", text) }, version)
        val end = buildJsonObject {
            put("v", 1)
            put("outcome", "completed")
            put("text", "the start of it")
            putJsonObject("full") { put("length", text.length); put("sha256", sha256(text)); put("text", text) }
        }
        store.completeStep(run, step, end, version)
        store.fileStore.save(run, FileContentPart(sha256(text), text.toByteArray().size.toLong(), "text/plain")) { text.byteInputStream() }
        store.requestStop(run, "bob", text, resumable = true)
        database.conversations(database.dataSource()).save(run, listOf(Message.User(text)), VersionedConversation.NO_VERSION)
    }

    /** Makes the run [run] with an approval nobody decided yet. */
    private suspend fun ask(store: JdbcExecutionStore, run: String) {
        val version = store.saveRun(run, RunStatus.Running, buildJsonObject { put("mine", "state") }, RunSnapshot.NO_VERSION)
        val binding = ApprovalBinding(run, StepKey("pay", 1), "pay", "hash", "alice", "acme", "1")
        store.requestApproval(run, APPROVAL, binding, Instant.parse("2100-01-01T00:00:00Z"), version)
    }

    suspend fun read(store: JdbcExecutionStore, run: String, file: String): JsonObject = buildJsonObject {
        put("note", said { store.loadApproval(run, APPROVAL)?.note })
        put("output", said { store.stepOutput(run, step) })
        put("file", said { store.fileStore.open(run, file)?.use { String(it.readBytes()) } })
    }

    /** What [read] returned, or the code it was refused with. */
    private suspend fun said(read: suspend () -> String?): String? = try {
        read()
    } catch (failure: Exception) {
        (failure as? KaitException ?: failure.cause as? KaitException)?.code ?: throw failure
    }

    fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    @JvmStatic
    fun main(args: Array<String>) {
        val answers = System.out
        System.setOut(System.err)
        val database = Database(JdbcDialect.valueOf(args[0]), System.getenv(Worker.URL_VARIABLE), args[1])
        val store = JdbcExecutionStore(database.dataSource(), database.dialect, database.prefix)
        generateSequence(::readlnOrNull).forEach { line ->
            val command = Json.parseToJsonElement(line).jsonObject
            fun text(field: String) = command.getValue(field).jsonPrimitive.content
            val answer = runBlocking {
                when (text("do")) {
                    "write" -> buildJsonObject { write(store, database, text("run"), text("note"), text("text")); put("done", true) }
                    else -> read(store, text("run"), text("file"))
                }
            }
            answers.println(answer)
            answers.flush()
        }
    }
}
