# Child agent example

A shop agent hands stock work to a warehouse agent with `childAgent`. The warehouse reserves a lamp, and then its
model provider refuses the API key (401). The turn stops and keeps its state. New agents over the same execution store
resume it with a working key: the reservation is not made again, and the shop answers.

Run it from the repository root; it is offline, with scripted models:

```bash
./gradlew :examples:child-agent:run
./gradlew :examples:child-agent:test
```

It prints:

```text
stopped: KAIT-E301, status 401; reserved so far: [lamp (reserve:ann:lamp)]
answer: The warehouse says: Done: lamp is reserved.
reserved: [lamp (reserve:ann:lamp)]
model requests: 5
```

The five requests are the shop's two and the warehouse's three, the refused one included.

The example keeps its runs in `InMemoryExecutionStore`, so the resume has to happen in the same process. With the
`JdbcExecutionStore` of `kait-store-jdbc` another process can resume it. How delegation works, what a person sees when
the warehouse waits for an approval, and the limits:
[Delegating to another agent](../../docs/guide/delegation.md). `childAgent`, `start` and `resume` are experimental.
