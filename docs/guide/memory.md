# Conversation memory and per-request context

An agent remembers a conversation when you give it a store for history (a checkpointer) and pass the same
`conversationId` on each call. Per-request facts, such as who is calling, travel as a typed context value instead.
Every snippet on this page compiles in the repository's build.

## Conversation memory

Pass a `conversationId` and a checkpointer, and history persists across calls:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/memory/Memory.kt#memory-agent+memory-invoke -->
```kotlin
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi

val agent = createAgent {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"))
    checkpointer = InMemoryCheckpointer()
}

agent.invoke("My name is Ryvn.", conversationId = "user-42")
val result = agent.invoke("What's my name?", conversationId = "user-42") // remembers
```

`InMemoryCheckpointer` bounds memory with `maxMessages` per conversation
(default 100, orphan tool results trimmed) and `maxConversations`
(default 1000, least-recently-used eviction; a run whose conversation
is evicted mid-run fails its save with KAIT-E124).

History kept in memory is lost when the process stops. Stores that keep it in a database (SQLite, PostgreSQL) are
experimental and described in [stores](../stores.md).

## Concurrent calls on one conversation

Concurrent runs on the same `conversationId` are serialized per agent
instance, so history stays coherent — including across a structured
output repair attempt; runs on different threads proceed in
parallel. Waiting for a busy thread counts toward the invoke
`timeout`. If saving history fails after a run completes,
Kait throws `CheckpointException` with the finished answer attached
as `exception.result` instead of silently losing it.

A turn (`start`, `resume`) that stopped while it saved its history keeps
its answer, and `resume` saves it if the conversation has not moved. See
[what is stored](../approval-in-the-loop.md#what-is-stored).

Per-thread serialization is per agent instance: two agent instances
serving one thread race on the same history. The stale save fails
with `ConversationVersionConflictException` (KAIT-E124) instead of
overwriting the other turn when the checkpointer's `versioning` is
the experimental `CompareAndSet`: the `InMemoryCheckpointer` the agents share in one
process, or the experimental `ConversationStoreCheckpointer` over a
store that spans your replicas, also behind a wrapper that forwards
`versioning`. A checkpointer that declares
`versioning = CheckpointVersioning.LastWriterWins` gets an unchecked
`save`, so the last writer wins and the other turn is lost silently. The
losing turn is never re-run. Route a thread to one agent instance,
or handle the conflict and retry the turn yourself if that is safe
for your tools.

## Typed per-request context

One agent instance should serve every request. Pass per-run context —
user, tenant, request id — as a typed value instead of closing over
request state in tools and hooks:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/context/TypedContext.kt#context-agent+context-invoke -->
```kotlin
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi

data class RequestContext(val userId: String, val tenantId: String)

val agent = createAgent<RequestContext> {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"), reasoningEffort = "none")
    checkpointer = InMemoryCheckpointer()
    tools {
        readTool<AccountInput>("lookup_account", "Look up an account") { input, context ->
            accounts.find(input.accountId, tenantId = context.tenantId)
        }
    }
    middleware {
        beforeAgent { state, context ->
            audit.log(context.userId, state.messages.size)
            state
        }
    }
}

// In a Ktor handler, per request:
val result = agent.invoke(message, RequestContext(userId, tenantId), conversationId = sessionId)
```

`AccountInput` is a `@Serializable` data class, and `accounts` and `audit` stand for your own services.
Context is passed per call, reaches every tool and hook, and is never
stored in agent state or conversation history. The snippet passes a
raw `sessionId` as the `conversationId`; in a real handler, namespace
that client-supplied id under the authenticated user first, with a
key no other user can produce (one that carries the user id and its
length, say), so the stored history is keyed by principal plus
session and two users cannot join each other's history by sending
the same id. The experimental `conversationIdFor(userId, sessionId)`
from `kait-ktor` is one way: it namespaces the id as the built-in
routes do. Without
`createAgent<Ctx>`, everything works exactly as in the quickstart.
