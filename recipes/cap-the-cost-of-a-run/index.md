# Put a cap on what a run may cost

> Kait 0.3.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

`budgetMiddleware` adds up the tokens of a run and stops it with a `BudgetExceededException`
([KAIT-E111](https://ryvn-dev.github.io/kait/errors/index.md#kait-e111)) when they cost more than you allow. `maxSteps` limits how often the model is asked.

```kotlin
import dev.ryvn.kait.BudgetExceededException
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.TokenPricing
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class Topic(val words: String)

fun researchAgent(model: ChatModel) = createAgent(model) {
    systemPrompt = "Look things up before you answer."
    maxSteps = 5
    middleware {
        use(budgetMiddleware(
            maxCost = 0.05,
            // What your provider asks for your model, per million tokens.
            pricing = TokenPricing(inputPerMillionTokens = 0.15, outputPerMillionTokens = 0.60),
        ))
    }
    tools {
        readTool<Topic>("look_up", "Notes about a topic") { "No notes on ${it.words}." }
    }
}

suspend fun main() {
    val agent = researchAgent(openAi("gpt-6-luna", reasoningEffort = "none"))
    try {
        println(agent.invoke("What do we know about lamps?").text)
    } catch (stopped: BudgetExceededException) {
        println("Stopped: ${stopped.message}")
    }
}
```

- Kait knows no prices. The two in the program are examples: put in those of your model.
- The cap is soft. Kait looks at it before each call to the model and before tools run, so a call that has started is
  finished and paid for. A final answer that crosses the cap is still returned.
- The cap counts one run. To count several together, wrap them in `withBudget(...) { }`. For tokens per user or per day,
  pass a `key`: [a limit over every run](https://ryvn-dev.github.io/kait/production/index.md#a-limit-over-every-run).
- `maxTokens = ...` caps tokens instead, with no prices.

[Cost and content guardrails](https://ryvn-dev.github.io/kait/production/index.md#cost-and-content-guardrails) has every rule.
