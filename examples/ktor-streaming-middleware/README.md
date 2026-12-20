# Ktor streaming and middleware example

An order assistant over HTTP, showing three things together: a
typed caller context, middleware, and streaming. Basic auth
produces a `Caller(userId, isAdmin)` principal (`alice` /
`wonderland` is the admin, `bob` / `builder` is not), and
`agentWithContext` hands that `Caller` to the agent as typed
context, so tools authorize against the authenticated user, not
against anything the model says.

The agent has a `lookup_order` read tool and a `cancel_order`
write tool whose `allow` check denies non-admins with
`only admins can cancel orders`. Two middleware wrap the run:
`budgetMiddleware(maxTokens = 20_000)` and
`toolTimeoutMiddleware(5.seconds)`. Orders live in an in-memory
store (`A-1001` shipped, `A-1002` processing) and conversation
history in an `InMemoryCheckpointer`; both reset on restart.

## Run

```bash
./gradlew :examples:ktor-streaming-middleware:run
./gradlew :examples:ktor-streaming-middleware:test
```

The server listens on port 8080. `POST /assistant` answers with
JSON; `POST /assistant/stream` streams Server-Sent Events:
`tool_started`, `tool_finished`, `token`, and a final `completed`
carrying the answer text. A `tool_finished` event reports the
outcome and `isError`, never the tool result, and a denied cancel
arrives as `outcome` `Rejected` while the denial reason goes to
the model, so it can explain itself in the answer.

```bash
curl -N -u bob:builder -H 'Content-Type: application/json' \
  -d '{"message":"Cancel order A-1001"}' \
  localhost:8080/assistant/stream
```

Without `OPENAI_API_KEY` an offline echo model answers
(`Offline echo: ...`) and calls no tools, so nothing is looked up
or cancelled. With a key set (default model `gpt-6-luna`,
`OPENAI_MODEL` to override), when the model calls `cancel_order`
for bob the `allow` check denies it and the order stays shipped;
for alice the same call is allowed, so she can cancel `A-1002`.

## Demo only

Do not deploy this as is. The passwords are hardcoded, basic auth
is the whole login story, and orders and history are in memory
only. Keep the shape — authenticated principal to typed context
to tool `allow` check — and replace the demo pieces with your
real auth, store, and checkpointer.
