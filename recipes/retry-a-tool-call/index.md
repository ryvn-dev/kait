# Retry a tool call

> Kait 0.3.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

A tool runs once unless you say otherwise. Give it `retry = ToolRetryPolicy.Transient(...)`, and Kait calls it again when
it fails, before the model hears of the failure.

```kotlin
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable
import java.io.IOException

@Serializable
data class StockQuery(val sku: String)

fun stockAgent(model: ChatModel, stock: suspend (String) -> Int) = createAgent(model) {
    systemPrompt = "Answer questions about our stock."
    tools {
        readTool<StockQuery>(
            "check_stock",
            "How many of a product are in stock",
            retry = ToolRetryPolicy.Transient(maxAttempts = 3),
        ) { query -> "${stock(query.sku)} in stock" }
    }
}

suspend fun main() {
    var calls = 0
    val agent = stockAgent(openAi("gpt-6-luna", reasoningEffort = "none")) { sku ->
        // Stands for your warehouse, which is down for the first two calls.
        if (++calls < 3) throw IOException("no answer about $sku")
        12
    }
    println(agent.invoke("How many of lamp-7 do we have?").text)
}
```

- `maxAttempts` counts the first try. Kait waits 100 to 200 ms before the second try and about twice as long before each
  further one, at most 5 seconds. `initialBackoff` changes the start.
- When the last try fails too, the model reads an error and can answer without the tool. What it reads is in
  [When a tool fails](https://ryvn-dev.github.io/kait/guide/tools/index.md#when-a-tool-fails).
- A [write tool](https://ryvn-dev.github.io/kait/guide/tools/index.md#a-write-tool) can be retried only with an `idempotencyKey`, because a try that failed
  may still have done the work. Every try sends the same key.
- A tool that hangs is retried only if it has a time limit, such as `toolCallTimeout = 10.seconds` in `createAgent { }`.

Failed calls to the model itself are repeated without any setting. See
[Time limits and retries](https://ryvn-dev.github.io/kait/guide/production/index.md#time-limits-and-retries).

[Tool retry](https://ryvn-dev.github.io/kait/production/index.md#tool-retry) has every rule.
