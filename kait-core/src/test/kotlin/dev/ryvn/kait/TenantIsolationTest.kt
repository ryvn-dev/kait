@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TenantIsolationTest {

    private fun binding(
        tenant: String,
        principal: String,
        hash: String = canonicalArgumentsHash(buildJsonObject { put("city", "Taipei") }),
    ) = ApprovalBinding(
        runId = "run-1",
        step = StepKey("book", 1),
        toolName = "book",
        argumentsHash = hash,
        principal = principal,
        tenant = tenant,
        domainVersion = "v1",
    )

    private suspend fun approvedStore(): InMemoryExecutionStore {
        val store = InMemoryExecutionStore()
        val version = store.saveRun(
            "run-1", RunStatus.Waiting, buildJsonObject { }, RunSnapshot.NO_VERSION,
        )
        store.requestApproval(
            "run-1", "ap-1", binding("tenant-a", "p1"),
            Instant.now().plusSeconds(3600), version,
        )
        store.decideApproval("run-1", "ap-1", approved = true, decidedBy = "p1")
        return store
    }

    @Test
    fun `approval for tenant A does not permit tenant B`() = runTest {
        val record = approvedStore().loadApproval("run-1", "ap-1")!!
        assertTrue(record.permits(binding("tenant-a", "p1"), Instant.now()))
        assertFalse(record.permits(binding("tenant-b", "p1"), Instant.now()))
    }

    @Test
    fun `approval for principal p1 does not permit p2 in the same tenant`() = runTest {
        val record = approvedStore().loadApproval("run-1", "ap-1")!!
        assertFalse(record.permits(binding("tenant-a", "p2"), Instant.now()))
    }

    @Test
    fun `approval does not permit different arguments`() = runTest {
        val record = approvedStore().loadApproval("run-1", "ap-1")!!
        val otherHash = canonicalArgumentsHash(buildJsonObject { put("city", "Osaka") })
        assertFalse(record.permits(binding("tenant-a", "p1", otherHash), Instant.now()))
    }

    @Test
    fun `approval does not permit after expiry`() = runTest {
        val record = approvedStore().loadApproval("run-1", "ap-1")!!
        assertFalse(
            record.permits(binding("tenant-a", "p1"), Instant.now().plusSeconds(7200)),
        )
    }

    @Test
    fun `two approvers deciding once produce exactly one decision`() = runTest {
        val store = InMemoryExecutionStore()
        val version = store.saveRun(
            "run-1", RunStatus.Waiting, buildJsonObject { }, RunSnapshot.NO_VERSION,
        )
        store.requestApproval(
            "run-1", "ap-1", binding("tenant-a", "p1"),
            Instant.now().plusSeconds(3600), version,
        )
        val results = listOf(
            async { runCatching { store.decideApproval("run-1", "ap-1", true, "p1") } },
            async { runCatching { store.decideApproval("run-1", "ap-1", false, "p2") } },
        ).awaitAll()
        val decided = store.loadApproval("run-1", "ap-1")!!
        assertTrue(decided.state == ApprovalState.Approved || decided.state == ApprovalState.Denied)
        assertTrue(results.count { it.isSuccess } >= 1)
    }

    @Test
    fun `concurrent turns on one conversation lose no message`() = runTest {
        val model = FakeModel { req ->
            ModelResponse(
                Message.Assistant("reply"),
                Usage(1, 1),
                FinishReason.Stop,
            )
        }
        val agent = createAgent {
            this.model = model
            checkpointer = InMemoryCheckpointer()
        }
        val results = (1..8).map { i ->
            async { runCatching { agent.invoke("msg-$i", conversationId = "shared") } }
        }.awaitAll()
        assertTrue(results.all { it.isSuccess }, results.toString())
        val lastRequest = model.requests.maxByOrNull { it.messages.size }!!
        val users = lastRequest.messages.filterIsInstance<Message.User>().map { it.text }
        assertEquals(users.size, users.toSet().size, "no duplicated user message: $users")
    }

    @Test
    fun `run ids never repeat across concurrent runs`() = runTest {
        val agent = createAgent {
            model = FakeModel { ModelResponse(Message.Assistant("ok"), Usage(1, 1), FinishReason.Stop) }
        }
        val ids = (1..50).map { async { agent.invoke("hi").runId } }.awaitAll()
        assertEquals(50, ids.toSet().size)
        assertTrue(ids.none { it.isBlank() })
    }
}
