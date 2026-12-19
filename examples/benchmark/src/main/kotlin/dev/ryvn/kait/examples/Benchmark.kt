package dev.ryvn.kait.examples

import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.ceil

@Serializable
data class WeatherInput(val city: String)

@Serializable
data class Sentiment(val label: String, val score: Double)

private fun fakeModel(mode: String, delayMs: Long = 0): FakeModel = FakeModel { request ->
    if (delayMs > 0) delay(delayMs)
    val last = request.messages.last()
    when {
        mode == "structured" -> ModelResponse(
            Message.Assistant("""{"label":"positive","score":0.9}"""),
            Usage(10, 5),
            FinishReason.Stop,
        )
        last is Message.ToolResult -> ModelResponse(
            Message.Assistant("It is sunny in Taipei."),
            Usage(10, 5),
            FinishReason.Stop,
        )
        mode == "tool" -> ModelResponse(
            Message.Assistant(
                "",
                listOf(
                    ToolCall(
                        "call_1",
                        "get_weather",
                        buildJsonObject { put("city", "Taipei") },
                    ),
                ),
            ),
            Usage(10, 5),
            FinishReason.ToolCalls,
        )
        else -> ModelResponse(
            Message.Assistant("Hello from the fake model."),
            Usage(10, 5),
            FinishReason.Stop,
        )
    }
}

private class StreamingFakeModel(private val chunks: Int) : ChatModel {
    override suspend fun complete(request: ModelRequest): ModelResponse =
        ModelResponse(Message.Assistant("token ".repeat(chunks)), Usage(10, 5), FinishReason.Stop)

    override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
        repeat(chunks) { emit(ModelChunk(textDelta = "token ")) }
        emit(ModelChunk(usage = Usage(10, 5), finishReason = FinishReason.Stop))
    }
}

private fun toolAgent(mode: String = "tool", delayMs: Long = 0, middleware: Boolean = false): SimpleAgent =
    createAgent {
        model = fakeModel(mode, delayMs)
        systemPrompt = "You are a helpful assistant."
        tools {
            readTool<WeatherInput>("get_weather", "Get the current weather for a city") { input ->
                "Sunny in ${input.city}"
            }
        }
        if (middleware) {
            middleware {
                beforeAgent { state -> state }
                beforeModel { state -> state }
                wrapModelCall { request, handler -> handler(request) }
                wrapToolCall { request, handler -> handler(request) }
                afterModel { state -> state }
                afterAgent { state -> state }
            }
        }
    }

private fun statsJson(name: String, warmup: Int, samplesNs: List<Long>): String {
    val sorted = samplesNs.sorted()
    fun percentile(p: Double): Double {
        val index = ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size) - 1
        return sorted[index] / 1000.0
    }
    val meanUs = samplesNs.average() / 1000.0
    val opsPerSec = 1_000_000.0 / meanUs
    return """"$name":{"n":${samplesNs.size},"warmup":$warmup,""" +
        """"mean_us":${"%.2f".format(meanUs)},"p50_us":${"%.2f".format(percentile(50.0))},""" +
        """"p95_us":${"%.2f".format(percentile(95.0))},"p99_us":${"%.2f".format(percentile(99.0))},""" +
        """"max_us":${"%.2f".format(sorted.last() / 1000.0)},"ops_per_sec":${"%.1f".format(opsPerSec)}}"""
}

private suspend fun measure(
    warmup: Int,
    iterations: Int,
    block: suspend () -> Unit,
): List<Long> {
    repeat(warmup) { block() }
    val samples = ArrayList<Long>(iterations)
    repeat(iterations) {
        val start = System.nanoTime()
        block()
        samples += System.nanoTime() - start
    }
    return samples
}

fun main(args: Array<String>) = runBlocking {
    if (args.firstOrNull() == "cold") {
        val agent = toolAgent()
        println(agent.invoke("What's the weather in Taipei?").text)
        return@runBlocking
    }

    val results = mutableListOf<String>()

    val simpleAgent = createAgent {
        model = fakeModel("simple")
        systemPrompt = "You are a helpful assistant."
    }
    results += statsJson(
        "simple_invoke", 1000,
        measure(1000, 1000) { simpleAgent.invoke("Hi") },
    )

    val tool = toolAgent()
    results += statsJson(
        "tool_loop", 1000,
        measure(1000, 1000) { tool.invoke("What's the weather in Taipei?") },
    )

    val toolMiddleware = toolAgent(middleware = true)
    results += statsJson(
        "tool_loop_middleware", 1000,
        measure(1000, 1000) { toolMiddleware.invoke("What's the weather in Taipei?") },
    )

    val structuredAgent = createAgent {
        model = fakeModel("structured")
        systemPrompt = "You are a helpful assistant."
    }
    results += statsJson(
        "structured_output", 1000,
        measure(1000, 1000) { structuredAgent.invoke<Sentiment>("Classify") },
    )

    val streamingAgent = createAgent {
        model = StreamingFakeModel(100)
        systemPrompt = "You are a helpful assistant."
    }
    val ttftSamples = mutableListOf<Long>()
    val streamSamples = measure(100, 300) {
        val start = System.nanoTime()
        var first = true
        streamingAgent.stream("Write tokens.").collect { event ->
            if (first && event is AgentEvent.Token) {
                ttftSamples += System.nanoTime() - start
                first = false
            }
        }
    }
    results += statsJson("streaming_100_chunks", 100, streamSamples)
    results += statsJson("streaming_ttft", 100, ttftSamples)

    results += statsJson(
        "agent_creation", 200,
        measure(200, 1000) { toolAgent(middleware = true) },
    )

    val delayedTool = toolAgent(delayMs = 10)
    results += statsJson(
        "tool_loop_10ms_delay", 20,
        measure(20, 200) { delayedTool.invoke("What's the weather in Taipei?") },
    )

    val concurrencySamples = measure(5, 30) {
        coroutineScope {
            (1..50).map {
                async { tool.invoke("What's the weather in Taipei?") }
            }.awaitAll()
        }
    }
    results += statsJson("tool_loop_concurrent_50_batch", 5, concurrencySamples)

    println("""{"side":"kait","scenarios":{${results.joinToString(",")}}}""")
}
