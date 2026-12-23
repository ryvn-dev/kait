package floor

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class WeatherInput(val city: String)

@Serializable
data class Sentiment(val label: String, val score: Double)

private object Probe

fun metadataVersion(type: Class<*>): String =
    type.getAnnotation(Metadata::class.java)?.metadataVersion?.joinToString(".")
        ?: error("${type.name} carries no kotlin.Metadata annotation.")

suspend fun main(args: Array<String>) {
    val compiler = args.singleOrNull() ?: error("Pass the consumer Kotlin version as the only argument.")
    val ownMetadata = metadataVersion(Probe::class.java)
    check(ownMetadata.split('.').take(2) == compiler.split('.').take(2)) {
        "This consumer was compiled with metadata $ownMetadata, not by Kotlin $compiler; check -PconsumerKotlin and kotlin-consumer-floor."
    }

    openAi(model = "gpt-test", apiKey = ApiKey("test-key"))
    val agent = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Oslo") }),
            FakeStep.reply("Coroutines are lightweight, structured concurrency for Kotlin."),
            FakeStep.reply("""{"label":"positive","score":0.9}"""),
        )
        systemPrompt = "You are a helpful assistant."
        tools {
            readTool<WeatherInput>("get_weather", "Get the current weather for a city") { input -> "Sunny in ${input.city}" }
        }
    }
    val result = agent.invoke("Explain coroutines in one sentence.")
    check(result.text == "Coroutines are lightweight, structured concurrency for Kotlin.") { "Unexpected reply: ${result.text}" }
    val sentiment = agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'")
    check(sentiment == Sentiment("positive", 0.9)) { "Unexpected structured output: $sentiment" }

    println(
        "Kait quickstart compiled by Kotlin $compiler (metadata $ownMetadata) against Kait metadata " +
            "${metadataVersion(FakeModel::class.java)}, kotlin-stdlib ${KotlinVersion.CURRENT} at run time, " +
            "Java ${Runtime.version().feature()}: ${result.text} $sentiment",
    )
}
