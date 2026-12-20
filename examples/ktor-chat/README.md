# Ktor chat example

The smallest Ktor integration: install the `Kait` plugin with an
agent, mount `kaitAgent("/chat")` inside your own `authenticate`
block, and Kait serves the chat route. The agent is a travel
assistant with one read tool, `get_weather`, and an
`InMemoryCheckpointer`, so conversation history lives in memory
and is gone on restart.

Authentication stays yours. This example uses Ktor basic auth with
two demo users (`alice` / `wonderland`, `bob` / `builder`) and
passes the authenticated name to Kait as `principalId`, so the
same `conversationId` keeps a separate history per user: bob never
sees alice's messages. A wrong password is rejected with `401`
before the agent runs.

## Run

```bash
./gradlew :examples:ktor-chat:run
./gradlew :examples:ktor-chat:test
```

The server listens on port 8080. Try:

```bash
curl -u alice:wonderland -H 'Content-Type: application/json' \
  -d '{"message":"Weather in Taipei?","conversationId":"trip"}' \
  localhost:8080/chat
```

The response JSON carries the answer in its `text` field. Send the
same `conversationId` again to continue the conversation, or omit
it as in the curl line the server prints on startup.

Without `OPENAI_API_KEY` an offline echo model answers
(`Offline echo: ...`) and never calls `get_weather`, so the route,
auth, and history work with no key and no network. With a key set,
the same agent runs on OpenAI (default model `gpt-6-luna`,
`OPENAI_MODEL` to override) and can call the weather tool, which
is a mock: it reports sunny, 24 C for every city.

## Demo only

Do not deploy this as is. The passwords are hardcoded, the weather
tool is a stub, and history is in memory only. Replace the basic
auth `validate` block with your real authentication, keep
`principalId` pointing at the authenticated user, and swap the
tool and checkpointer for real ones.
