# Container-backed integration tests

Services for the store contract suites and fault-injection runs.
Everything binds to 127.0.0.1 only and uses throwaway credentials
written in `compose.yaml`; never reuse them outside a test machine.

## PostgreSQL versions

```sh
docker compose -f integration/compose.yaml up -d postgres17
KAIT_TEST_POSTGRES_URL="jdbc:postgresql://127.0.0.1:55417/kait_test?user=kait&password=kait-test-only" \
./gradlew :kait-store-jdbc:test :kait-ktor:test --tests '*Postgres*'
```

`:kait-ktor:test` adds the race of two servers on one stored
conversation (`PostgresStructuredOutputRaceTest`); it lives there
because kait-store-jdbc does not depend on the routes. The filter
applies to `:kait-ktor:test` only, whose other tests use no
PostgreSQL.

Ports: PostgreSQL 15 on 55415, 16 on 55416, 17 on 55417, 18 on
55418. Tests are skipped with a stated assumption when
`KAIT_TEST_POSTGRES_URL` is unset, so the normal build needs no
containers. Record one compatibility row per version actually run;
an unrun version is not a pass.

## Fault proxy

`toxiproxy` fronts PostgreSQL 17: create a proxy from 15432 to
postgres17:5432 through its API on 127.0.0.1:55474, then add
toxics (connection cut mid-transaction, latency, reset on commit).
Expected behaviour: a typed store error or a version conflict,
never a half-written run and never a silent success.

## Not covered here

The scripted OpenAI-compatible server and the real MCP peer run
in-process in the module test suites (MockEngine and a scripted
in-memory transport), which keeps them deterministic; a container
image for either is future work, not a current claim.
