@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.TokenEstimator
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolContent
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.deleteUnnamedFiles
import dev.ryvn.kait.core.stopRun
import dev.ryvn.kait.middleware.summarizationMiddleware
import dev.ryvn.kait.released.Desk
import dev.ryvn.kait.released.Errand
import dev.ryvn.kait.released.Outside
import dev.ryvn.kait.released.PlainContent
import dev.ryvn.kait.released.Stops
import dev.ryvn.kait.released.WorkerProcess
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.toolFile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.addJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** What the stores write through a codec, which the page docs/guide/encrypt-stored-text.md lists, and what they refuse to read. */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
abstract class JdbcStoredContentTest {
    protected abstract val dialect: JdbcDialect

    protected open fun prepareStorage() {}

    @Serializable
    private data class Item(val item: String)

    private lateinit var storage: WorkerDatabase
    private val codec = ScramblingCodec()
    private val owner = TurnOwner(principal = "alice", tenant = "acme")

    @BeforeEach
    fun createTables(): Unit = runBlocking {
        prepareStorage()
        storage = WorkerDatabase(dialect)
        executions(null).createSchema()
        conversations(null).createSchema()
    }

    @AfterEach
    fun dropTables() {
        if (::storage.isInitialized) storage.close()
    }

    private val source: DataSource get() = storage.database.dataSource()

    private fun executions(codec: StoredContentCodec?, source: DataSource = this.source, clock: Clock? = null) =
        JdbcExecutionStore(source, dialect, storage.database.prefix, clock, codec = codec)

    private fun conversations(codec: StoredContentCodec?, source: DataSource = this.source) =
        JdbcConversationStore(source, dialect, "${storage.database.prefix}conversations", codec = codec)

    // Where text ends up

    /** `table.column` of every column of this test's tables, with all that its rows hold, as text. */
    private fun everyColumn(): Map<String, List<String>> {
        val prefix = storage.database.prefix
        val tables = if (dialect == JdbcDialect.Sqlite) {
            storage.database.rows("SELECT name FROM sqlite_master WHERE type = 'table'")
        } else {
            storage.database.rows("SELECT tablename FROM pg_tables WHERE schemaname = current_schema()")
        }.map { it.single()!! }.filter { it.startsWith(prefix) }
        return tables.flatMap { table ->
            storage.database.connected { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT * FROM $table").use { row ->
                        val names = List(row.metaData.columnCount) { row.metaData.getColumnName(it + 1) }
                        val columns = names.map { mutableListOf<String>() }
                        while (row.next()) {
                            columns.forEachIndexed { index, values ->
                                when (val value = row.getObject(index + 1)) {
                                    null -> Unit
                                    is ByteArray -> values += String(value, Charsets.UTF_8)
                                    else -> values += value.toString()
                                }
                            }
                        }
                        columns.mapIndexed { index, values -> "${table.removePrefix(prefix)}.${names[index]}" to values }
                    }
                }
            }
        }.toMap()
    }

    /** The columns the page lists in the table under [heading]. */
    private fun documented(heading: String): Set<String> =
        File("../docs/guide/encrypt-stored-text.md").readText().substringAfter("\n$heading\n").substringBefore("\n#").lines()
            .filter { it.startsWith("| `kait_") }
            .flatMap { line ->
                val (table, columns) = line.split("|").let { it[1] to it[2] }
                Regex("`(\\w+)`").findAll(columns).map { "${table.trim().trim('`').removePrefix("kait_")}.${it.groupValues[1]}" }
            }.toSet()

    private val throughTheCodec: Set<String> get() = documented("## What goes through the codec")

    private val staysReadable: Set<String> get() = documented("## What stays readable")

    /** Marks each field, stores it all, and then finds each mark where [readable] says, and in no other column. */
    private suspend fun assertFoundOnlyIn(readable: Map<String, Set<String>>, neededFields: Set<String> = emptySet(), store: suspend (mark: (String) -> String) -> Unit) {
        val marks = Collections.synchronizedMap(sortedMapOf<String, String>())
        store { field -> marks.getOrPut(field) { "MARK-$field-7Q" } }
        assertEquals(emptySet(), neededFields - marks.keys, "fields the test never filled")
        val columns = everyColumn()
        val found = marks.mapValues { (_, mark) -> columns.filterValues { values -> values.any { mark in it } }.keys.toSortedSet().toSet() }
        assertEquals(marks.mapValues { (field, _) -> readable[field].orEmpty().toSortedSet().toSet() }.toString(), found.toString())
        val undocumented = found.values.flatten().toSet() - staysReadable
        assertEquals(emptySet(), undocumented, "columns with text of the application that the page does not list as readable")
        assertAllEncoded(columns)
    }

    private fun assertAllEncoded(columns: Map<String, List<String>>) {
        for (column in throughTheCodec) {
            for (value in columns.getValue(column)) assertTrue(value.startsWith("kait-codec:scrambled:"), "$column holds plain content: $value")
        }
    }

    @Test
    fun `the page lists every column, as readable or as going through the codec`() {
        val columns = everyColumn().keys.filterNot { it.startsWith("arrivals.") || it.startsWith("heard.") }.toSet()
        assertEquals(emptySet(), throughTheCodec intersect staysReadable)
        assertEquals((columns - throughTheCodec).toSortedSet().toString(), staysReadable.toSortedSet().toString())
        assertEquals(emptySet(), throughTheCodec - columns)
    }

    @Test
    fun `text given to the stores is found only in the columns the page lists as readable`(): Unit = runBlocking {
        val runTables = listOf(
            "runs", "steps", "approvals", "run_leases", "run_record_heads", "run_record_events", "run_record_aliases", "files", "file_chunks",
        )
        val readable = mapOf(
            "run-id" to runTables.map { "$it.run_id" }.toSet(),
            "step-id" to setOf("steps.step_id", "run_record_aliases.source_key"),
            "approval-id" to setOf("approvals.approval_id", "run_record_aliases.source_key"),
            "tool" to setOf("steps.tool"),
            "idempotency-key" to setOf("steps.idempotency_key"),
            "tenant" to setOf("approvals.tenant"),
            "principal" to setOf("approvals.principal"),
            "approver" to setOf("approvals.decided_by"),
            "limit-key" to setOf("limit_totals.limit_key"),
            "conversation-id" to setOf("conversations.conversation_id", "conversations_hwm.conversation_id"),
        )
        assertFoundOnlyIn(readable) { mark ->
            val store = executions(codec)
            val run = mark("run-id")
            val pay = StepKey(mark("step-id"), 1)
            val text = { field: String -> buildJsonObject { put("text", mark(field)) } }
            store.withRunLease(run) {
                var version = store.saveRun(run, RunStatus.Running, text("state"), RunSnapshot.NO_VERSION)
                val binding = ApprovalBinding(run, pay, mark("tool"), mark("arguments-hash"), mark("principal"), mark("tenant"), mark("domain-version"))
                version = store.requestApproval(run, mark("approval-id"), binding, Instant.now().plusSeconds(600), version)
                store.decideApproval(run, mark("approval-id"), true, mark("approver"), mark("note"), text("changed-arguments"))
                val intent = buildJsonObject {
                    put("v", 1)
                    put("tool", mark("tool"))
                    put("idempotencyKey", mark("idempotency-key"))
                    put("arguments", text("arguments"))
                    put("approvalId", mark("approval-id"))
                    putJsonArray("limits") {
                        addJsonObject { put("name", mark("limit-name")); put("key", mark("limit-key")); put("amount", 1); put("max", 10) }
                    }
                }
                version = store.startStep(run, pay, intent, version)
                val end = buildJsonObject {
                    put("v", 1)
                    put("outcome", "completed")
                    put("text", mark("result"))
                    putJsonObject("full") { put("length", 3); put("sha256", "0"); put("text", mark("whole-output")) }
                }
                version = store.completeStep(run, pay, end, version)
                version = store.startStep(run, StepKey("fails", 1), text("other-intent"), version)
                store.failStep(run, StepKey("fails", 1), text("error"), version)
            }
            store.requestStop(run, mark("who-stops"), mark("stop-reason"), resumable = true)
            val bytes = mark("file").toByteArray()
            store.fileStore.save(run, FileContentPart(sha256(bytes), bytes.size.toLong(), "text/plain", mark("file-name"))) { bytes.inputStream() }
            conversations(codec).save(
                mark("conversation-id"),
                listOf(
                    Message.System(mark("system")), Message.User(mark("user")),
                    Message.Assistant(mark("assistant"), listOf(ToolCall(mark("call-id"), mark("called-tool"), text("call-arguments"), mark("arguments-error")))),
                    Message.ToolOutput(mark("call-id"), mark("tool-output"), toolName = mark("called-tool")),
                ),
                VersionedConversation.NO_VERSION,
            )
            assertEquals(mark("whole-output"), store.stepOutput(run, pay))
            assertEquals(mark("note"), store.loadApproval(run, mark("approval-id"))!!.note)
            assertEquals(mark("stop-reason"), store.stopRequest(run)!!.reason)
        }
        val used = conversations(null).tableName.let { codec.encoded.toSortedSet().toString() }
        assertEquals(throughTheCodec.toSortedSet().toString(), used, "the columns the page says go through the codec")
    }

    @Test
    fun `text of a turn is found only in the columns the page lists as readable`(): Unit = runBlocking {
        val readable = mapOf(
            "conversation-id" to setOf("conversations.conversation_id", "conversations_hwm.conversation_id"),
            "approver" to setOf("approvals.decided_by"),
            "description" to setOf("run_configs.payload"),
            "limit-reason" to setOf("run_configs.payload"),
            "key-item" to setOf("steps.idempotency_key"),
        )
        val handled = setOf(
            "read-result", "cut-off", "made-file", "made-file-name", "artifact", "tool-error", "write-result", "because", "summary", "key-item",
        )
        assertFoundOnlyIn(readable, handled) { mark ->
            fun agent(answers: FakeModel): SimpleAgent = createAgent {
                model = answers
                systemPrompt = mark("system-prompt")
                maxRetries = 0
                maxToolOutputChars = 200
                executionStore = executions(codec)
                checkpointer = ConversationStoreCheckpointer(conversations(codec))
                middleware {
                    use(
                        summarizationMiddleware(
                            FakeModel { dev.ryvn.kait.ModelResponse(Message.Assistant(mark("summary"))) }, triggerTokens = 6, keepMessages = 2,
                            estimator = TokenEstimator { it.size },
                        ),
                    )
                }
                tools {
                    readTool<Item, ToolContent>("look", mark("description")) { item ->
                        ToolContent(mark("read-result") + item.item + "x".repeat(300) + mark("cut-off"))
                            .withParts(listOf(toolFile(mark("made-file").toByteArray(), name = mark("made-file-name"))))
                            .withArtifact("artifact", mark("artifact"))
                    }
                    readTool<Item>("break", "Fails") { _ -> throw ToolException("break", mark("tool-error")) }
                    writeTool<Item>(
                        "pay", "Pay",
                        allow = { _, _ -> ToolDecision.Allow },
                        idempotencyKey = { item, _ -> "pay:" + (if (item.item.startsWith("MARK")) mark("key-item") else item.item) },
                        approval = requireApproval(
                            principal = { _, _ -> "alice" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                            approvers = { _, _ -> true }, expiresIn = 1.hours, editable = true,
                            because = { _, _ -> mark("because") }, onlyWhen = { _, _, _ -> true },
                        ),
                        limits = listOf(limitTotal(max = 100, key = { _, _ -> "all" }, amount = { _, _ -> 1 }, because = mark("limit-reason"))),
                    ) { _, _, _ -> mark("write-result") }
                }
            }
            fun item(text: String) = buildJsonObject { put("item", text) }
            val history = List(6) { if (it % 2 == 0) Message.User(mark("old-question")) else Message.Assistant(mark("old-answer")) }
            conversations(codec).save(mark("conversation-id"), history, VersionedConversation.NO_VERSION)
            // One model for all of the turn's agents: a summary changes the history that byRound counts in.
            val answers = FakeModel.ofSteps(
                FakeStep.toolCall("look", item(mark("read-arguments"))),
                FakeStep.toolCall("break", item(mark("broken-arguments"))),
                FakeStep.toolCall(mark("unknown-tool"), item(mark("unknown-arguments"))),
                FakeStep.toolCall("pay", item(mark("write-arguments"))),
                FakeStep.toolCall("pay", item(mark("rejected-arguments"))),
                FakeStep.reply(mark("reply")),
            )
            val asked = assertIs<Turn.AwaitingApproval>(agent(answers).start(mark("question"), "turn", mark("conversation-id"), owner))
            val paid = ApprovalDecision.approve(asked.approvals.single().approvalId, mark("approver"), item(mark("edited-arguments")), mark("decision-note"))
            val again = assertIs<Turn.AwaitingApproval>(agent(answers).resume("turn", owner, paid))
            val no = ApprovalDecision.reject(again.approvals.single().approvalId, mark("approver"), mark("rejection"))
            assertEquals(mark("reply"), assertIs<Turn.Completed>(agent(answers).resume("turn", owner, no)).result.text)

            val waiting = assertIs<Turn.AwaitingApproval>(agent(FakeModel.ofSteps(FakeStep.toolCall("pay", item(mark("write-arguments"))))).start(mark("question"), "stopped", owner = owner))
            assertEquals(1, waiting.approvals.size)
            executions(codec).stopRun("stopped", mark("who-stops"), mark("stop-reason"))
        }
        assertTrue("steps.output" in codec.encoded, "a cut output was kept: ${codec.encoded}")
    }

    @Serializable
    private data class Transfer(val cents: Long, val urgent: Boolean, val code: String)

    @Test
    fun `a number, a yes or no and a short text of a call or a message are readable in no column but a limit's total`(): Unit = runBlocking {
        fun transfer(cents: Long) = buildJsonObject { put("cents", cents); put("urgent", true); put("code", "z~") }
        val answers = FakeModel.ofSteps(
            FakeStep.toolCall("quote", transfer(918273645)), FakeStep.toolCall("send", transfer(918273645)), FakeStep.reply("918273645 z~"),
        )
        val agent = createAgent {
            model = answers
            maxRetries = 0
            executionStore = executions(codec)
            checkpointer = ConversationStoreCheckpointer(conversations(codec))
            tools {
                readTool<Transfer, Transfer>("quote", "Quote") { it }
                writeTool<Transfer, Transfer>(
                    "send", "Send",
                    allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { _, _ -> "k1" },
                    approval = requireApproval(
                        principal = { _, _ -> "alice" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                        approvers = { _, _ -> true }, expiresIn = 1.hours, editable = true,
                    ),
                    limits = listOf(limitTotal(max = 2_000_000_000, key = { _, _ -> "all" }, amount = { sent, _ -> sent.cents }, because = "a limit")),
                ) { sent, _, _ -> sent }
            }
        }
        val asked = assertIs<Turn.AwaitingApproval>(agent.start("send 918273645 z~", "turn", "talk", owner))
        val changed = ApprovalDecision.approve(asked.approvals.single().approvalId, "ann", transfer(918273646), "918273645 z~")
        assertIs<Turn.Completed>(agent.resume("turn", owner, changed))

        val columns = everyColumn()
        fun holding(text: Regex) = columns.filterValues { values -> values.any(text::containsMatchIn) }.keys
        assertEquals(setOf("limit_totals.used"), holding(Regex("91827364[56]")))
        assertEquals(emptySet(), holding(Regex("z~")) + holding(Regex("urgent\\W+true")))
        assertAllEncoded(columns)
        val filled = throughTheCodec.filter { columns.getValue(it).isNotEmpty() }.toSortedSet()
        assertEquals("[approvals.edited_arguments, approvals.note, approvals.payload, conversations.payload, runs.payload, steps.payload]", "$filled")
    }

    @Test
    fun `decimals, large numbers and text of any script come back exactly from every column`(): Unit = runBlocking {
        val text = "0.10 Zu\u0308rich \u91d1\u984d \u05e9\u05dc\u05d5\u05dd \ud83d\udc69\u200d\ud83d\udc67 \u2028\ufeff"
        val json = """{"decimal":0.1234567890123456789012345678901234567890,"scale":1.10,"largest":9223372036854775807,""" +
            """"least":-9223372036854775808,"beyond":18446744073709551616,"exponent":1E+400,"text":"$text"}"""
        val values = Json.parseToJsonElement(json).jsonObject
        assertEquals(json, values.toString())
        for ((run, through) in listOf("plain" to null, "sealed" to codec, "left" to leaving("scrambled"))) {
            val store = executions(through)
            var version = store.saveRun(run, RunStatus.Running, values, RunSnapshot.NO_VERSION)
            val binding = ApprovalBinding(run, StepKey("a", 1), "pay", text, "alice", "acme", text)
            version = store.requestApproval(run, "a1", binding, Instant.now().plusSeconds(600), version)
            store.decideApproval(run, "a1", true, "ann", text, values)
            val end = buildJsonObject {
                put("v", 1); put("outcome", "completed"); put("text", "cut"); put("values", values)
                putJsonObject("full") { put("length", json.length); put("sha256", sha256(json.toByteArray())); put("text", json) }
            }
            version = store.completeStep(run, StepKey("ends", 1), end, store.startStep(run, StepKey("ends", 1), values, version))
            store.failStep(run, StepKey("fails", 1), values, store.startStep(run, StepKey("fails", 1), values, version))
            store.requestStop(run, "bob", text, resumable = true)
            val bytes = json.toByteArray()
            store.fileStore.save(run, FileContentPart(sha256(bytes), bytes.size.toLong(), "text/plain")) { bytes.inputStream() }
            val messages = listOf(Message.User(text), Message.Assistant(text, listOf(ToolCall("c1", "pay", values))), Message.ToolOutput("c1", json))
            conversations(through).save(run, messages, VersionedConversation.NO_VERSION)

            val stored = store.loadRun(run)!!
            assertEquals(json, stored.run.state.toString(), run)
            val completed = stored.steps.filterIsInstance<StepRecord.Completed>().single()
            val failed = stored.steps.filterIsInstance<StepRecord.Failed>().single()
            assertEquals(listOf(json, json, json, json), listOf(completed.intent, (completed.result as JsonObject)["values"], failed.intent, failed.error).map { "$it" }, run)
            assertEquals(json, store.stepOutput(run, StepKey("ends", 1)), run)
            val approval = store.loadApproval(run, "a1")!!
            assertEquals(listOf(text, json, text, text), listOf(approval.note, "${approval.editedArguments}", approval.binding.argumentsHash, approval.binding.domainVersion), run)
            assertEquals(text, store.stopRequest(run)!!.reason, run)
            assertContentEquals(bytes, store.fileStore.open(run, sha256(bytes))!!.use { it.readBytes() }, run)
            val loaded = conversations(through).load(run).messages
            assertEquals(messages, loaded, run)
            assertEquals(json, "${(loaded[1] as Message.Assistant).toolCalls.single().arguments}", run)
        }
    }

    // Old rows, other codecs, other versions

    /** [codec] under [name], which reads what it made and leaves new content as it is. */
    private fun leaving(name: String): StoredContentCodec = object : StoredContentCodec by codec {
        override val name = name
        override fun encode(content: ByteArray, place: StoredPlace): ByteArray? = null
    }

    private fun desk(codec: StoredContentCodec?, clock: Clock? = null) = Desk(
        executions(codec, clock = clock), conversations(codec), Outside(storage.database), "here", Stops({ null }) {},
    )

    private suspend fun Desk.start(errand: Errand, run: String): Turn =
        agentFor(errand).start(errand.message(run), Desk.PRINCIPAL, run, "conversation-$run", owner)

    private suspend fun Desk.resume(errand: Errand, run: String, vararg decisions: ApprovalDecision): Turn =
        agentFor(errand).resume(run, Desk.PRINCIPAL, owner, *decisions)

    private fun approved(turn: Turn): Array<ApprovalDecision> =
        assertIs<Turn.AwaitingApproval>(turn).approvals.map { ApprovalDecision.approve(it.approvalId, by = "manager-bob") }.toTypedArray()

    private fun column(sql: String): List<String?> = storage.database.rows(sql.replace("kait_", storage.database.prefix)).map { it.single() }

    /** A turn that notes "a", asks a person about paying "b", and answers; what ran is in [done]. */
    private fun clerk(codec: StoredContentCodec?, answers: FakeModel, done: MutableList<String>): SimpleAgent = createAgent {
        model = answers
        maxRetries = 0
        executionStore = executions(codec)
        checkpointer = ConversationStoreCheckpointer(conversations(codec))
        tools {
            writeTool<Item>("note", "Note", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { item, _ -> item.item }) { item, _, _ ->
                done += item.item
                "noted"
            }
            writeTool<Item>(
                "pay", "Pay",
                allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { item, _ -> item.item },
                approval = requireApproval(
                    principal = { _, _ -> "alice" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                    approvers = { _, _ -> true }, expiresIn = 1.hours,
                ),
            ) { item, _, _ ->
                done += item.item
                "paid"
            }
        }
    }

    @Test
    fun `a turn with plain rows and rows of a codec goes on, and repeats no write`(): Unit = runBlocking {
        val onlyReading = object : StoredContentCodec by codec {
            override fun encode(content: ByteArray, place: StoredPlace): ByteArray? = null
        }
        val plain = "{"
        val sealed = "kait-codec:scrambled:"
        for ((run, first, then) in listOf(Triple("switched-on", null, codec), Triple("switched-off", codec, onlyReading))) {
            val done = mutableListOf<String>()
            fun item(text: String) = buildJsonObject { put("item", text) }
            val answers = FakeModel.ofSteps(FakeStep.toolCall("note", item("a")), FakeStep.toolCall("pay", item("b")), FakeStep.reply("done"))
            val history = listOf(Message.User("before"), Message.Assistant("yes"))
            conversations(first).save(run, history, VersionedConversation.NO_VERSION)
            val asked = clerk(first, answers, done).start("go", run, run, owner)
            assertEquals(listOf("a"), done, run)

            val result = assertIs<Turn.Completed>(clerk(then, answers, done).resume(run, owner, *approved(asked)), run).result

            assertEquals(listOf("a", "b"), done, run)
            val rows = column("SELECT payload FROM kait_steps WHERE run_id = '$run' ORDER BY run_version")
            val forms = rows.map { row -> listOf(plain, sealed).single { row!!.startsWith(it) } }
            assertEquals(if (first == null) listOf(plain, sealed) else listOf(sealed, plain), forms, run)
            assertEquals(result.messages, conversations(then).load(run).messages, run)
            assertEquals(history, result.messages.take(2), run)
            assertEquals(2, executions(then).loadRun(run)!!.steps.count { it is StepRecord.Completed }, run)
        }
    }

    @Test
    fun `the same end recorded again is known by its content, not by its bytes`(): Unit = runBlocking {
        val store = executions(codec)
        var version = store.saveRun("r1", RunStatus.Running, JsonNull, RunSnapshot.NO_VERSION)
        val end = buildJsonObject { put("receipt", "42") }
        for ((id, record) in listOf<Pair<String, suspend (JsonObject, Long) -> Long>>(
            "paid" to { end, at -> store.completeStep("r1", StepKey("paid", 1), end, at) },
            "failed" to { end, at -> store.failStep("r1", StepKey("failed", 1), end, at) },
        )) {
            val started = store.startStep("r1", StepKey(id, 1), JsonPrimitive("intent"), version)
            version = record(end, started)
            val stored = column("SELECT payload FROM kait_steps WHERE step_id = '$id'")
            assertEquals(version, record(end, started))
            assertEquals(stored, column("SELECT payload FROM kait_steps WHERE step_id = '$id'"))
            assertFailsWith<dev.ryvn.kait.ExecutionConflictException> { record(buildJsonObject { put("receipt", "43") }, started) }
        }
        version = store.saveRun("r1", RunStatus.Running, end, version)
        val once = column("SELECT payload FROM kait_runs")
        store.saveRun("r1", RunStatus.Running, end, version)
        assertNotEquals(once, column("SELECT payload FROM kait_runs"), "this codec makes other bytes each time")
    }

    /** What reads content of the run "r1", the conversation "c1" and the file [file], or changes them on the strength of it. */
    private fun readers(codec: StoredContentCodec?, file: String): Map<String, suspend () -> Any?> {
        val store = executions(codec)
        return mapOf(
            "loadRun" to { store.loadRun("r1") },
            "listResumableRuns" to { store.listResumableRuns(10, null) },
            "listRuns" to { store.listRuns(10) },
            "runRecord" to { store.runRecord("r1") },
            "stepOutput" to { store.stepOutput("r1", StepKey("done", 1)) },
            "loadApproval" to { store.loadApproval("r1", "a1") },
            "listApprovals" to { store.listApprovals(10) },
            "decideApproval" to { store.decideApproval("r1", "a2", true, "ann") },
            "stopRequest" to { store.stopRequest("r1") },
            "requestStop" to { store.requestStop("r1", "bob", null, resumable = false) },
            "startStep" to { store.startStep("r1", StepKey("open", 1), JsonNull, store(null).version("r1")) },
            "completeStep" to { store.completeStep("r1", StepKey("open", 1), JsonNull, store(null).version("r1")) },
            "deleteFinishedRuns" to { store.deleteFinishedRuns(Instant.now().plusSeconds(60), 10) },
            "conversation" to { conversations(codec).load("c1") },
            "file" to { store.fileStore.open("r1", file)!!.use { it.readBytes() } },
            "file store of its own" to { JdbcFileStore(source, dialect, storage.database.prefix, codec = codec).open("r1", file)!!.use { it.readBytes() } },
        )
    }

    private fun store(codec: StoredContentCodec?) = executions(codec)

    private fun JdbcExecutionStore.version(run: String): Long =
        column("SELECT version FROM kait_runs WHERE run_id = '$run'").single()!!.toLong().also { check(tablePrefix == storage.database.prefix) }

    @Test
    fun `no reader takes content it cannot decode for empty content, and none changes anything`(): Unit = runBlocking {
        val store = executions(codec)
        var version = store.saveRun("r1", RunStatus.Running, JsonNull, RunSnapshot.NO_VERSION)
        for (id in listOf("a1", "a2")) {
            val binding = ApprovalBinding("r1", StepKey(id, 1), "pay", "h", "alice", "acme", "1")
            version = store.requestApproval("r1", id, binding, Instant.now().plusSeconds(600), version)
        }
        store.decideApproval("r1", "a1", true, "ann", "a note", JsonObject(emptyMap()))
        val full = buildJsonObject {
            put("v", 1); put("outcome", "completed"); put("text", "cut")
            putJsonObject("full") { put("length", 3); put("sha256", "0"); put("text", "whole") }
        }
        version = store.completeStep("r1", StepKey("done", 1), full, store.startStep("r1", StepKey("done", 1), JsonNull, version))
        store.startStep("r1", StepKey("open", 1), JsonNull, version)
        store.requestStop("r1", "bob", "later", resumable = true)
        val bytes = "a file".toByteArray()
        store.fileStore.save("r1", FileContentPart(sha256(bytes), bytes.size.toLong(), "text/plain")) { bytes.inputStream() }
        conversations(codec).save("c1", listOf(Message.User("hello")), VersionedConversation.NO_VERSION)
        // A finished run with a step that has no end: what the step holds of a limit is in its start.
        val finished = store.saveRun("r2", RunStatus.Running, JsonNull, RunSnapshot.NO_VERSION)
        store.saveRun("r2", RunStatus.Finished, JsonNull, store.startStep("r2", StepKey("open", 1), JsonNull, finished))
        val before = everyColumn()

        for ((why, reader) in listOf("no codec" to null, "another codec" to ScramblingCodec("other"), "another key" to ScramblingCodec(key = 8))) {
            for ((what, read) in readers(reader, sha256(bytes))) {
                val failure = runCatching { read() }.exceptionOrNull()
                val refused = if (what.startsWith("file")) assertIs<IOException>(failure, "$what with $why").cause else failure
                assertEquals("KAIT-E259", assertIs<KaitConfigurationException>(refused, "$what with $why: $failure").code, "$what with $why")
            }
            assertEquals(before, everyColumn(), "a refused call changed a row ($why)")
        }
        val unread = readers(codec, sha256(bytes)) - setOf("decideApproval", "requestStop", "startStep", "completeStep", "deleteFinishedRuns")
        for ((what, read) in unread) assertTrue(read() != null, what)
        assertEquals(1, store.deleteFinishedRuns(Instant.now().plusSeconds(60), 10))
    }

    @Test
    fun `content moved to another row is refused`(): Unit = runBlocking {
        val store = executions(codec)
        for (run in listOf("r1", "r2")) store.saveRun(run, RunStatus.Running, JsonPrimitive(run), RunSnapshot.NO_VERSION)
        storage.database.update(
            "UPDATE kait_runs SET payload = (SELECT payload FROM kait_runs WHERE run_id = 'r2') WHERE run_id = 'r1'".replace("kait_", storage.database.prefix),
        )
        assertEquals("KAIT-E259", assertFailsWith<KaitConfigurationException> { store.loadRun("r1") }.code)
        assertEquals(JsonPrimitive("r2"), store.loadRun("r2")!!.run.state)
    }

    private fun plain(release: ReleaseBeside): WorkerProcess =
        storage.process(release.classpath, release.name, mainClass = PlainContent::class.java.name)

    /** What [run] left in the columns of content, but for the time and the random id of its stop request. */
    private fun kept(run: String): Map<String, String> = listOf(
        "runs.payload", "runs.stop_request", "steps.payload", "steps.output", "approvals.payload", "approvals.edited_arguments", "approvals.note",
        "file_chunks.bytes", "conversations.payload",
    ).associateWith { column ->
        val (table, name) = column.split('.')
        val value = when {
            name != "bytes" -> name
            dialect == JdbcDialect.Sqlite -> "CAST(bytes AS TEXT)"
            else -> "convert_from(bytes, 'UTF8')"
        }
        val kept = column("SELECT $value FROM kait_$table WHERE ${if (table == "conversations") "conversation_id" else "run_id"} = '$run'").single()!!
        kept.replace(run, "RUN").let { if (name == "stop_request") it.replace(Regex(""""(id|atMs)":("[^"]*"|\d+)"""), "$1") else it }
    }

    private fun answers(note: String, output: String = note, file: String = note) =
        buildJsonObject { put("note", note); put("output", output); put("file", file) }

    private val refusal = "KAIT-E259"

    /** [text] as the earlier release and this build store it, read and loaded: [prefixed] are the columns this build writes `kait-codec::` in. */
    private class Case(val text: String, val prefixed: Set<String>, val before: JsonObject)

    private val texts = setOf("approvals.note", "steps.output")
    private val cases = listOf("a note", "kait-codec:", "kait-codec: a note", "kait-codec::", "kait-codec::a note").map { Case(it, emptySet(), answers(it)) } + listOf(
        Case("kait-codec:x:a note", setOf("file_chunks.bytes"), answers("kait-codec:x:a note", file = refusal)),
        Case("kait-codec:scrambled:a note", setOf("file_chunks.bytes"), answers("kait-codec:scrambled:a note", file = refusal)),
        Case("kait-codec:x:eA==", texts + "file_chunks.bytes", answers(refusal)),
        Case("kait-codec:scrambled:eA==", texts + "file_chunks.bytes", answers(refusal)),
        Case("kait-codec::kait-codec:x:eA==", texts, answers("kait-codec:x:eA==", file = "kait-codec::kait-codec:x:eA==")),
    )

    @Test
    fun `without a codec content is written as the earlier release does it, but for a prefix where it looks encoded, and read back exactly`(): Unit = runBlocking {
        val earlier = plain(ReleaseBeside.Earlier)
        for ((index, case) in cases.withIndex()) {
            val text = case.text
            val file = PlainContent.sha256(text)
            earlier.must("write", "old-$index", "note" to text, "text" to text)
            PlainContent.write(executions(null), storage.database, "new-$index", text, text)
            val asBefore = kept("old-$index").mapValues { (column, value) -> if (column in case.prefixed) "kait-codec::$value" else value }
            assertEquals(asBefore, kept("new-$index"), text)
            fun seen(column: String) = if (column in case.prefixed) "kait-codec::$text" else text
            val byTheEarlier = answers(seen("approvals.note"), seen("steps.output"), seen("file_chunks.bytes"))
            assertEquals(byTheEarlier, earlier.must("read", "new-$index", "file" to file), text)
            for (reader in listOf(executions(null), executions(codec), executions(leaving("other")))) {
                assertEquals(answers(text), PlainContent.read(reader, "new-$index", file), text)
                val loaded = reader.loadRun("new-$index")!!
                assertEquals(text, (loaded.steps.single().intent as JsonObject)["arguments"]!!.jsonPrimitive.content)
                assertEquals(text, reader.stopRequest("new-$index")!!.reason)
            }
            assertEquals(listOf(Message.User(text)), conversations(codec).load("new-$index").messages)
        }
    }

    @Test
    fun `without a codec the newest release stores the same content as this build, and each reads the other's exactly`(): Unit = runBlocking {
        val newest = plain(ReleaseBeside.Newest)
        for ((index, case) in cases.withIndex()) {
            val text = case.text
            val file = PlainContent.sha256(text)
            newest.must("write", "old-$index", "note" to text, "text" to text)
            PlainContent.write(executions(null), storage.database, "new-$index", text, text)
            assertEquals(kept("old-$index"), kept("new-$index"), text)
            assertEquals(answers(text), newest.must("read", "new-$index", "file" to file), text)
            assertEquals(answers(text), PlainContent.read(executions(null), "old-$index", file), text)
        }
    }

    @Test
    fun `rows of the earlier release are read as they are, but for what looks encoded, which its prefix makes readable`(): Unit = runBlocking {
        val earlier = plain(ReleaseBeside.Earlier)
        for ((index, case) in cases.withIndex()) {
            val run = "old-$index"
            val file = PlainContent.sha256(case.text)
            earlier.must("write", run, "note" to case.text, "text" to case.text)
            for (reader in listOf(executions(null), executions(codec))) {
                assertEquals(case.before, PlainContent.read(reader, run, file), case.text)
                // A run is loaded with its notes.
                if (case.before.text("note") == refusal) {
                    val refused = assertFailsWith<KaitConfigurationException> { reader.loadRun(run) }
                    for (part in listOf("column note", "('$run', 'a1')", "before any process on these tables had a codec of that name", "Put kait-codec:: before it")) {
                        assertTrue(part in refused.message!!, refused.message)
                    }
                } else {
                    assertEquals(case.text, (reader.loadRun(run)!!.steps.single().intent as JsonObject)["arguments"]!!.jsonPrimitive.content)
                }
                assertEquals(case.text, reader.stopRequest(run)!!.reason)
            }
            for (reader in listOf(conversations(null), conversations(codec))) assertEquals(listOf(Message.User(case.text)), reader.load(run).messages)
        }
        val looks = cases.indexOfFirst { it.text == "kait-codec:x:eA==" }
        val prefix = storage.database.prefix
        storage.database.update("UPDATE ${prefix}approvals SET note = 'kait-codec::' || note WHERE run_id = 'old-$looks'")
        storage.database.update("UPDATE ${prefix}steps SET output = 'kait-codec::' || output WHERE run_id = 'old-$looks'")
        storage.database.connected { connection ->
            connection.prepareStatement("UPDATE ${prefix}file_chunks SET bytes = ? WHERE run_id = 'old-$looks'").use {
                it.setBytes(1, "kait-codec::kait-codec:x:eA==".toByteArray())
                it.executeUpdate()
            }
        }
        for (reader in listOf(executions(null), executions(codec))) {
            assertEquals(answers("kait-codec:x:eA=="), PlainContent.read(reader, "old-$looks", PlainContent.sha256("kait-codec:x:eA==")))
            assertEquals(1, reader.loadRun("old-$looks")!!.steps.size)
        }
    }

    @Test
    fun `what a codec leaves as it is reads the same to the earlier release, to a store without a codec and to one with it`(): Unit = runBlocking {
        val earlier = plain(ReleaseBeside.Earlier)
        for ((index, case) in cases.withIndex()) {
            val text = case.text
            val run = "left-$index"
            val file = PlainContent.sha256(text)
            PlainContent.write(executions(leaving("scrambled")), storage.database, run, text, text)
            fun seen(column: String) = if (column in case.prefixed) "kait-codec::$text" else text
            assertEquals(answers(seen("approvals.note"), seen("steps.output"), seen("file_chunks.bytes")), earlier.must("read", run, "file" to file), text)
            for (reader in listOf(executions(null), executions(codec))) {
                assertEquals(answers(text), PlainContent.read(reader, run, file), text)
                assertEquals(text, (reader.loadRun(run)!!.steps.single().intent as JsonObject)["arguments"]!!.jsonPrimitive.content)
                assertEquals(text, reader.stopRequest(run)!!.reason)
            }
        }
    }

    @Test
    fun `the earlier release reads encrypted outputs and files as they are, and refuses the rest`(): Unit = runBlocking {
        val earlier = plain(ReleaseBeside.Earlier)
        PlainContent.write(executions(codec), storage.database, "sealed", "secret", "secret")
        val answer = earlier.must("read", "sealed", "file" to PlainContent.sha256("secret"))
        assertEquals("KAIT-E217", answer.text("note"))
        for (field in listOf("output", "file")) assertTrue(answer.text(field)!!.startsWith("kait-codec:scrambled:"), "$answer")
    }

    @Test
    fun `no clean-up changes a row it cannot decode, and each deletes only what it was asked to`(): Unit = runBlocking {
        val soon = Instant.now().plusSeconds(60)
        val names = listOf("none" to null, "other" to ScramblingCodec("other"), "left" to leaving("other"))
        for ((name, blind) in names) {
            val store = executions(codec)
            val file = PlainContent.sha256("a file")
            val part = FileContentPart(file, 6, "text/plain")
            suspend fun run(id: String, state: JsonObject = JsonObject(emptyMap()), open: Boolean = false, status: RunStatus = RunStatus.Finished) {
                var version = store.saveRun(id, RunStatus.Running, state, RunSnapshot.NO_VERSION)
                version = store.startStep(id, StepKey("s", 1), JsonNull, version)
                if (!open) version = store.completeStep(id, StepKey("s", 1), JsonNull, version)
                if (status != RunStatus.Running) store.saveRun(id, status, state, version)
                store.fileStore.save(id, part) { "a file".byteInputStream() }
            }
            run("going", status = RunStatus.Running)
            run("over")
            run("open", open = true)
            conversations(codec).save("c1", listOf(Message.User("hello")), VersionedConversation.NO_VERSION)
            conversations(codec).save("c2", listOf(Message.User("hello")), VersionedConversation.NO_VERSION)
            val before = everyColumn()
            suspend fun refused(what: String, call: suspend () -> Unit) {
                val refusal = assertFailsWith<KaitConfigurationException>("$what, $name") { call() }
                assertEquals("KAIT-E259", refusal.code, "$what, $name")
                assertEquals(before, everyColumn(), "$what, $name")
            }

            executions(blind).createSchema()
            conversations(blind).createSchema()
            conversations(blind).migrateSchema()
            assertEquals(3, executions(blind).fileStore.saved(soon, null, 10).size)
            assertEquals(before, everyColumn(), name)
            // It fills empty columns of a step from what the step holds.
            refused("migrateSchema") { executions(blind).migrateSchema() }
            // It reads which files a run names, and so deletes none of a run it cannot read.
            refused("deleteUnnamedFiles") { deleteUnnamedFiles(executions(blind), executions(blind).fileStore, soon) }
            // It reads what a started step holds, and so deletes no run in a call that comes to one.
            refused("deleteFinishedRuns") { executions(blind).deleteFinishedRuns(soon, 10) }

            // Finished runs without a started step, by state and age, whatever their content.
            storage.database.update("DELETE FROM ${storage.database.prefix}steps WHERE run_id = 'open'")
            assertEquals(2, executions(blind).deleteFinishedRuns(soon, 10), name)
            assertEquals(listOf("going"), column("SELECT run_id FROM kait_runs"), name)
            assertEquals(listOf("going"), column("SELECT run_id FROM kait_files"), name)
            // One conversation and one file, by their ids.
            conversations(blind).deleteConversation("c1")
            assertEquals(listOf("c2"), column("SELECT conversation_id FROM kait_conversations"), name)
            assertEquals(0, executions(blind).fileStore.delete("going", setOf(sha256("another".toByteArray()))), name)
            assertEquals(listOf(Message.User("hello")), conversations(codec).load("c2").messages, name)
            assertEquals("a file", store.fileStore.open("going", file)!!.use { String(it.readBytes()) }, name)
            assertEquals(1, store.loadRun("going")!!.steps.size, name)
            assertEquals(1, executions(blind).fileStore.delete("going"), name)
            assertEquals(1, store.loadRun("going")!!.steps.size, name)

            conversations(codec).deleteConversation("c2")
            for (table in listOf("runs", "steps", "conversations_hwm")) storage.database.update("DELETE FROM ${storage.database.prefix}$table")
        }
    }

    @Test
    fun `a file of several rows comes back whole`(): Unit = runBlocking {
        val bytes = ByteArray(2 * 1024 * 1024 + 9) { (it * 7).toByte() }
        val part = FileContentPart(sha256(bytes), bytes.size.toLong(), "application/octet-stream")
        val files = executions(codec).fileStore
        files.save("r1", part) { bytes.inputStream() }
        assertContentEquals(bytes, files.open("r1", part.id)!!.use { it.readBytes() })
        assertEquals(listOf("3"), column("SELECT count(*) FROM kait_file_chunks"))
    }

    @Test
    fun `a worker of each release and one of this build without the codec refuse what was written through it`(): Unit = runBlocking {
        Outside(storage.database).create()
        val asked = desk(codec).start(Errand.Payment, "sealed")
        val earlier = storage.process(ReleaseBeside.Earlier.classpath, "earlier")
        val newest = storage.process(ReleaseBeside.Newest.classpath, "newest")
        val without = storage.process(Build.Current, "without")
        for ((worker, code) in listOf(earlier to "KAIT-E217", newest to "KAIT-E259", without to "KAIT-E259")) {
            assertEquals(code, worker.refusal("resume", "sealed", "errand" to Errand.Payment), worker.log())
            assertEquals(code, worker.refusal("decide", "sealed", "errand" to Errand.Payment, "approve" to approvalIds(asked)))
            assertEquals(code, worker.refusal("story", "sealed"))
        }
        assertEquals(emptyList(), Outside(storage.database).arrivals("sealed"))
        for ((run, released) in mapOf("plain-1" to earlier, "plain-2" to newest)) {
            val plain = approvalIds(desk(null).start(Errand.Payment, run))
            assertEquals("completed", released.must("resume", run, "errand" to Errand.Payment, "approve" to plain).text("turn"))
        }
        assertIs<Turn.Completed>(desk(codec).resume(Errand.Payment, "sealed", *approved(asked)))
        assertEquals(listOf("pay:sealed:a"), Outside(storage.database).arrivals("sealed"))
    }

    private fun approvalIds(turn: Turn): List<String> = assertIs<Turn.AwaitingApproval>(turn).approvals.map { it.approvalId }

    private fun WorkerProcess.refusal(what: String, run: String, vararg fields: Pair<String, Any?>): String? = ask(what, run, *fields).text("refused")

    private fun JsonObject.text(key: String): String? = get(key)?.jsonPrimitive?.contentOrNull

    // A codec that fails, and when it is called

    /** [codec], failing with a database's own exception for contention while [failing] says so of the call. */
    private inner class Failing(private val failing: (place: StoredPlace, content: String?) -> Boolean) : StoredContentCodec by codec {
        val failures = AtomicInteger()

        override fun encode(content: ByteArray, place: StoredPlace): ByteArray = tried(place, String(content)) { codec.encode(content, place) }

        override fun decode(encoded: ByteArray, place: StoredPlace): ByteArray = tried(place, null) { codec.decode(encoded, place) }

        private fun tried(place: StoredPlace, content: String?, call: () -> ByteArray): ByteArray {
            if (!failing(place, content)) return call()
            failures.incrementAndGet()
            throw SQLException("the key table is locked", "40001", 5)
        }
    }

    private fun payer(store: JdbcExecutionStore, paid: MutableList<String>): SimpleAgent = createAgent {
        model = FakeModel.byRound(FakeStep.toolCall("pay", buildJsonObject { put("item", "x") }), FakeStep.reply("done"))
        maxRetries = 0
        executionStore = store
        tools {
            writeTool<Item>("pay", "Pay", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { item, _ -> item.item }) { _, _, key ->
                paid += key
                "paid"
            }
        }
    }

    @Test
    fun `a codec that fails at the start of a write keeps it from running, and is not tried again as a busy database is`(): Unit = runBlocking {
        val paid = mutableListOf<String>()
        val failing = Failing { place, content -> place.table == "steps" && content != null }
        assertEquals("KAIT-E259", assertFailsWith<KaitConfigurationException> { payer(executions(failing), paid).start("go", "t1", owner = owner) }.code)
        assertEquals(emptyList(), paid)
        assertEquals(1, failing.failures.get())
        assertEquals(emptyList(), column("SELECT step_id FROM kait_steps"))
        assertIs<Turn.Completed>(payer(executions(codec), paid).resume("t1", owner))
        assertEquals(listOf("x"), paid)
    }

    @Test
    fun `a write whose end the codec could not encode has an unknown outcome and is not run again`(): Unit = runBlocking {
        val paid = mutableListOf<String>()
        val anHourAgo = Clock.offset(Clock.systemUTC(), Duration.ofHours(-1))
        val failing = Failing { place, content -> place.table == "steps" && content != null && "\"result\"" in content }
        assertFailsWith<Exception> { payer(executions(failing, clock = anHourAgo), paid).start("go", "t1", owner = owner) }
        assertEquals(listOf("x"), paid)
        assertEquals(1, failing.failures.get())
        val open = executions(codec).loadRun("t1")!!.outcomeUnknown.single()
        assertIs<StepRecord.Started>(open)

        val refused = assertFailsWith<dev.ryvn.kait.ExecutionConflictException> { payer(executions(codec), paid).resume("t1", owner) }

        assertEquals(dev.ryvn.kait.ExecutionConflictReason.StepOutcomeUnknown, refused.reason)
        assertEquals(listOf("x"), paid)
    }

    @Test
    fun `the codec is called inside a transaction only for what the transaction itself has to know`(): Unit = runBlocking {
        val open = AtomicInteger()
        val watched = WatchedDataSource(source)
        // Every transaction of the stores runs a statement before it has content to encode or decode.
        val connections = Collections.synchronizedSet(mutableSetOf<Any>())
        watched.after = { connection, sql ->
            if (sql == WatchedDataSource.CLOSE) connections -= connection else connections += connection
            open.set(connections.size)
        }
        val inside = Collections.synchronizedSet(sortedSetOf<String>())
        var what = ""
        val seen = object : StoredContentCodec by codec {
            private fun note(call: String, place: StoredPlace) {
                if (open.get() > 0) inside += "$what: $call ${place.table}.${place.column}"
            }

            override fun encode(content: ByteArray, place: StoredPlace): ByteArray = codec.encode(content, place).also { note("encode", place) }

            override fun decode(encoded: ByteArray, place: StoredPlace): ByteArray = codec.decode(encoded, place).also { note("decode", place) }
        }
        val store = executions(seen, watched.dataSource)
        val history = conversations(seen, watched.dataSource)
        suspend fun <T> during(name: String, block: suspend () -> T): T {
            what = name
            return block()
        }
        val step = StepKey("pay", 1)
        val full = buildJsonObject {
            put("v", 1); put("outcome", "completed"); put("text", "cut")
            putJsonObject("full") { put("length", 3); put("sha256", "0"); put("text", "whole") }
        }
        var version = during("save") { store.saveRun("r1", RunStatus.Running, JsonNull, RunSnapshot.NO_VERSION) }
        val binding = ApprovalBinding("r1", step, "pay", "h", "alice", "acme", "1")
        version = during("ask") { store.requestApproval("r1", "a1", binding, Instant.now().plusSeconds(600), version) }
        during("decide") { store.decideApproval("r1", "a1", true, "ann", "a note", JsonObject(emptyMap())) }
        version = during("start") { store.startStep("r1", step, JsonNull, version) }
        during("end") { store.completeStep("r1", step, full, version) }
        during("read") {
            store.loadRun("r1")
            store.listRuns(10)
            store.listResumableRuns(10, null)
            store.runRecord("r1")
            store.stepOutput("r1", step)
            store.loadApproval("r1", "a1")
            store.approvalByReference(store.approvalReference("r1", "a1")!!)
            store.listApprovals(10)
            history.load("c1")
        }
        during("converse") { history.save("c1", listOf(Message.User("hello")), VersionedConversation.NO_VERSION) }
        during("read") { history.load("c1") }
        during("stop") { store.requestStop("r1", "bob", null, resumable = true) }
        during("file") { store.fileStore.save("r1", FileContentPart(sha256("f".toByteArray()), 1, "text/plain")) { "f".byteInputStream() } }
        during("read") { store.fileStore.open("r1", sha256("f".toByteArray()))!!.use { it.readBytes() } }

        assertEquals(
            listOf(
                "decide: decode approvals.payload", "end: decode steps.payload", "end: encode steps.payload", "file: encode file_chunks.bytes",
                "stop: encode runs.stop_request",
            ),
            inside.toList(),
        )
        assertNull(store.stopRequest("r2"))
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

class SqliteStoredContentTest : JdbcStoredContentTest() {
    override val dialect = JdbcDialect.Sqlite
}

class PostgresStoredContentTest : JdbcStoredContentTest() {
    override val dialect = JdbcDialect.PostgreSql

    override fun prepareStorage() = PostgresTestDatabase.assumeAvailable("the PostgreSQL tests of a codec")
}
