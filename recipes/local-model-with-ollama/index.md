# Run on a local model with Ollama

> Kait 0.3.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

Ollama speaks the protocol of OpenAI's Chat Completions, so you call `openAi` with another `baseUrl`. There is no key,
and none is sent.

Start Ollama, get the model with `ollama pull llama3.2`, then run this program:

```kotlin
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi

fun localAgent(baseUrl: String = "http://localhost:11434/v1") = createAgent {
    model = openAi(model = "llama3.2", baseUrl = baseUrl)
    systemPrompt = "Answer in one sentence."
}

suspend fun main() {
    println(localAgent().invoke("What is a coroutine?").text)
}
```

- `model` is the name Ollama lists for it (`ollama list`).
- The first answer can take long, because Ollama loads the model first. A whole call may take 120 seconds unless you
  set `timeout`, for example `timeout = 10.minutes`.
- Not every local model can call tools or keep to a schema: [check your endpoint](https://ryvn-dev.github.io/kait/guide/models/index.md#check-your-endpoint)
  once before you build on them.
- Another server with the same protocol, such as vLLM, needs only its own `baseUrl`. If it wants a key, pass
  `apiKey = ApiKey(...)`.

The full page is [Models](https://ryvn-dev.github.io/kait/guide/models/index.md).
