# Fake model testing example

Test an agent without a provider, a key, or the network. The
agent under test is a warehouse assistant with one read tool,
`check_stock`, over an in-memory `Inventory`. `FakeModel` from
`kait-test` stands in for the provider: script the model's side
of the conversation with `FakeStep.toolCall(...)`,
`FakeStep.reply(...)`, `FakeStep.replyChunks(...)`, and
`FakeStep.error(...)`, then assert on the result and on
`model.requests`, every request the agent actually sent.

That makes the middle of the run assertable, not just the final
text: the tool result fed back to the model, the tools offered on
the first request, and how many requests a failure took.

## Run

```bash
./gradlew :examples:fake-model-testing:run
./gradlew :examples:fake-model-testing:test
```

`run` streams one question ("How many KB-001 keyboards do we
have?") and prints each event: a `[calling check_stock ...]`
line, `[check_stock returned: 12 units of KB-001 in stock]`, then
the answer tokens. Without `OPENAI_API_KEY` a scripted
`FakeModel` calls the tool and replies; with a key set, the same
agent runs on OpenAI (default model `gpt-6-luna`, `OPENAI_MODEL`
to override). The tests always use `FakeModel` and run offline.

Tests cover the scripted tool loop feeding the tool result back
to the model, a failing tool (unknown SKU) being reported to the
model as an error result instead of failing the run, a transient
provider failure (`503`) being retried, a provider outage
surfacing as `ProviderException` after the retries, streaming
emitting tool events, tokens, then completed in that order, and
a provider failure surfacing from the stream.

To extend it, script a different conversation: an unknown SKU, a
`FakeStep.error(...)` before the reply, or `replyChunks` to check
how your code handles partial tokens.
