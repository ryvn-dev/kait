# Memory and per-request context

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
    model = openAi("gpt-6-luna")
    checkpointer = InMemoryCheckpointer()
}

agent.invoke("My name is Ryvn.", conversationId = "user-42")
val result = agent.invoke("What's my name?", conversationId = "user-42") // remembers
```

> **Warning:** History kept in memory is lost when the process stops.

`InMemoryCheckpointer` bounds memory in two ways:

- `maxMessages` per conversation (default 100). Orphan tool results are trimmed.
- `maxConversations` (default 1000), with least-recently-used eviction. A run whose conversation is evicted mid-run fails
  its save with KAIT-E124.

> **Note:** Stores that keep it in a database (SQLite, PostgreSQL) are experimental and described in
> [stores](../stores.md).

## At a glance

| To | Remember |
|---|---|
| [Keep a conversation](#conversation-memory) | Pass the same `conversationId` on each call, and give the agent a checkpointer. |
| [Delete a conversation](#deleting-a-conversation) | The messages go, the id stays: make it opaque. |
| [Take several calls at once](#concurrent-calls-on-one-conversation) | One agent instance runs the calls of one conversation one after the other. |
| [Run several agent instances](#two-agent-instances) | They race on the same history: route a conversation to one of them, or handle the conflict. |
| [Pass who is calling](#typed-per-request-context) | Context is passed per call, and never stored in conversation history. |
| [Take an id from the client](#an-id-from-the-client) | Namespace it under the authenticated user first. |

## Deleting a conversation

The experimental `JdbcConversationStore.deleteConversation(id)` deletes the messages of one conversation. A run that
loaded the conversation before cannot bring it back: its save fails with KAIT-E124. The store keeps the id and the number
of its last version for that, so choose ids that say nothing about a person. A turn (`start`) keeps messages in the
execution store as well, until `deleteFinishedRuns` deletes its run.

## Concurrent calls on one conversation

Concurrent runs on the same `conversationId` are serialized per agent instance, so history stays coherent, including
across a structured output repair attempt. Runs on different conversations proceed in parallel. Waiting for a busy
conversation counts toward the invoke `timeout`.

A tool or hook that asks its own agent for the conversation its run holds would wait for itself. That call throws
KAIT-E149 at once and does nothing: pass another `conversationId`, or none. Kait knows such a call by its coroutine, so
one made outside it, as with `runBlocking` in a blocking handler, still waits until the `timeout`.

### When a save fails

If saving history fails after a run completes, Kait throws `CheckpointException` with the finished answer attached as
`exception.result` instead of silently losing it.

A turn (`start`, `resume`) that stopped while it saved its history keeps its answer. When the checkpointer checks
versions, `resume` saves it if the conversation has not moved, and saves nothing if the conversation already holds this
turn. See [what is stored](../approval-in-the-loop.md#what-is-stored).

### Two agent instances

Two agent instances serving one conversation race on the same history. What happens to the stale save depends on the
checkpointer's `versioning`:

With the experimental `CompareAndSet`, it fails with `ConversationVersionConflictException` (KAIT-E124) instead of
overwriting the other turn. The `InMemoryCheckpointer` the agents share in one process has it. So does the experimental
`ConversationStoreCheckpointer` over a store that spans your replicas. Both keep it behind a wrapper that forwards
`versioning`.

> **Warning:** With `versioning = CheckpointVersioning.LastWriterWins`, the `save` is unchecked, so the last writer wins
> and the other turn is lost silently.

The losing turn is never re-run. Route a conversation to one agent instance, or handle the conflict and retry the turn
yourself if that is safe for your tools.

## Typed per-request context

One agent instance should serve every request. Pass per-run context (user, tenant, request id) as a typed value instead of
closing over request state in tools and hooks:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/context/TypedContext.kt#context-agent+context-invoke -->
```kotlin
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi

data class RequestContext(val userId: String, val tenantId: String)

val agent = createAgent<RequestContext> {
    model = openAi("gpt-6-luna", reasoningEffort = "none")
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
Context is passed per call, reaches every tool and hook, and is never stored in agent state or conversation history.
Without `createAgent<Ctx>`, everything works exactly as in the quickstart.

### An id from the client

The snippet passes a raw `sessionId` as the `conversationId`.

> **Warning:** In a real handler, first namespace that client-supplied id under the authenticated user, with a key no
> other user can produce, such as one that carries the user id and its length. The stored history is then keyed by
> principal plus session, and two users cannot join each other's history by sending the same id.

The experimental `conversationIdFor(userId, sessionId)` from `kait-ktor` is one way: it namespaces the id as the
built-in routes do.
