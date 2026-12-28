# Ask several, keep n

A recipe: ask several agents the same question at once and go on with all of their answers, or with the first n.
In memory it is a few lines of coroutines. `readChildren` (experimental, in `kait-strategies`) is the stored form: the
answers and the choice of which were kept are in the execution store, so a restart goes on with the same answers.

## In memory

Each snippet on this page shows the imports that the ones above it do not.

Every answer, by name. The first reviewer that fails cancels the others, and its failure is thrown:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/several/AskSeveralTest.kt#ask-all -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

suspend fun askAll(reviewers: Map<String, SimpleAgent>, question: String): Map<String, String> = coroutineScope {
    reviewers.map { (name, reviewer) -> async { name to reviewer.invoke(question).text } }.awaitAll().toMap()
}
```

The first n answers; the reviewers that were not needed are cancelled:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/several/AskSeveralTest.kt#keep-first -->
```kotlin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

suspend fun askAndKeepFirst(n: Int, reviewers: Map<String, SimpleAgent>, question: String): Map<String, String> = coroutineScope {
    val answers = Channel<Pair<String, String>>(reviewers.size)
    val asked = reviewers.map { (name, reviewer) -> launch { answers.send(name to reviewer.invoke(question).text) } }
    val kept = List(n) { answers.receive() }
    asked.forEach { it.cancel() }
    kept.toMap()
}
```

Both keep nothing. When the process stops, every reviewer is asked again, and the first n of the second time can
be other reviewers than the first time. That is fine when nothing was done with the answers yet.

## Stored: `readChildren`

When a write follows the answers, the write must see the same answers after a restart. `readChildren` stores each
answer as a [read step](../durable-steps.md#read-steps) and then the keys that were kept:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/several/AskSeveralTest.kt#stored -->
```kotlin
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.runScope
import dev.ryvn.kait.strategies.Keep
import dev.ryvn.kait.strategies.readChildren
import kotlin.time.Duration.Companion.seconds

suspend fun reviewAndFile(
    desk: SimpleAgent,
    store: ExecutionStore,
    legal: SimpleAgent,
    finance: SimpleAgent,
    security: SimpleAgent,
    file: suspend (key: String, reviews: String) -> String,
): String = desk.runScope(store, "contract-7") {
    val question = "May we sign contract 7?"
    val reviews = readChildren<String>(
        "reviews", 1, boundTo = question,
        "legal" to { legal.invoke(question).text },
        "finance" to { finance.invoke(question).text },
        "security" to { security.invoke(question).text },
        keep = Keep.first(2),
        timeout = 60.seconds,
    )
    val text = reviews.entries.joinToString("\n") { (reviewer, answer) -> "$reviewer: $answer" }
    durableStep<String>("file", 1, boundTo = text) { file("contract-7", text) }
}
```

Add `implementation("io.github.ryvn-dev:kait-strategies:$kaitVersion")`, at the version of your other Kait modules. It is
on Maven Central from 0.3.0-alpha.1. The scope needs an execution store.

- **A later entry returns what was kept.** Once the kept keys are stored, they and their answers are returned and
  nobody is asked. Before that, a reviewer whose answer is stored is not asked again and counts first; the others are
  asked from their beginning, and their model is paid again.
- **No branch writes.** A write tool, a child agent or a durable step in a branch is refused with KAIT-E146 before it
  runs, and the call ends with that error. Do the write after the call, with what it returned.
- **`keep`** is `Keep.All` (the default: the first failure ends the call), `Keep.first(n)` (the first n answers; a
  failure is passed over while n can still arrive) or `Keep.atLeast(n)` (every answer there is when all ended or the
  timeout came, when there are n).
- **`timeout`** bounds the whole call. When it comes before `keep` is met, KAIT-E103 names the reviewers that were
  still running.
- **The answers come back in the order of the arguments**, of one type that kotlinx.serialization can store, and
  always as the store holds them.
- **Every branch has ended when the call returns.** A branch that ignores its cancellation holds the call for up to
  10 seconds; then KAIT-E103 names it and no kept keys are stored.
- **A call that cannot work is refused before anybody is asked** (KAIT-E239): no branch, more than 16, a blank key, a
  key with a `/`, the same key twice, an n outside 1 to the number of branches, or an answer type that cannot be
  stored.

To go on with steps that write or wait for a person, see [Run a plan](run-a-plan.md).

Without a run lease, two workers on one run can each ask the reviewers. One stores its kept keys; the other returns
those same keys or fails with KAIT-E147 or KAIT-E126, and never returns other keys. A worker whose branch is told
that the other moved the run on (KAIT-E126, `StaleVersion`) fails with that error at once: it cancels its other
branches and waits for none of them.
