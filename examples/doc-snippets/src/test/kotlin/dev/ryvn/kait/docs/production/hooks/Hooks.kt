package dev.ryvn.kait.docs.production.hooks

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.Message
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.json.JsonObject

private val logger = object {
    fun info(line: String) = println(line)
}

private val strongModel: ChatModel = openAi(apiKey = "unused", model = "gpt-6-luna")
private val cheapModel: ChatModel = openAi(apiKey = "unused", model = "gpt-6-luna-mini")

private val auditLog = object {
    fun record(name: String, arguments: JsonObject) = Unit
}

private val metrics = object {
    fun record(usage: Usage) = Unit
}

// region hooks
val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    systemPrompt = "You are a helpful assistant."
    tools { /* ... */ }

    middleware {
        // Once per run, before the loop starts.
        beforeAgent { state ->
            state.copy(messages = state.messages.takeLast(20)
                .dropWhile { it is Message.ToolResult })
        }

        // Before every model call. Return the (possibly updated) state.
        beforeModel { state ->
            logger.info("step ${state.step}, ${state.messages.size} messages")
            state
        }

        // Around every model call. Swap models, retry, fall back, cache.
        wrapModelCall { request, handler ->
            handler(request.copy(model = if (request.step == 0) strongModel else cheapModel))
        }

        // Around every tool execution. Audit, time out, redact.
        wrapToolCall { request, handler ->
            auditLog.record(request.name, request.arguments)
            handler(request)
        }

        // After every model response.
        afterModel { state -> state }

        // Once per run, after the loop ends.
        afterAgent { state ->
            metrics.record(state.usage)
            state
        }
    }
}
// endregion
