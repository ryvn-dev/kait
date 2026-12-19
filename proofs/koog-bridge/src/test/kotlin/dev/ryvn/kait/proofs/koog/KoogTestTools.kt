package dev.ryvn.kait.proofs.koog

import ai.koog.agents.core.tools.SimpleTool
import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.serialization.JSONSerializer
import ai.koog.serialization.typeToken
import kotlinx.serialization.Serializable

@Serializable
data class CityArgs(@property:LLMDescription("City name") val city: String)

@Serializable
enum class Seat { Window, Aisle }

@Serializable
data class BookingArgs(
    @property:LLMDescription("Flight number") val flight: String,
    val seats: Int,
    val seat: Seat? = null,
    val notes: List<String> = emptyList(),
)

/** A Koog tool that sees [ToolCallMetadata]: records every call and answers with [answer]. */
open class RecordingTool<A>(
    argsType: ai.koog.serialization.TypeToken,
    name: String,
    description: String,
    private val answer: suspend (A) -> String,
) : ToolBase<A, String>(argsType, typeToken<String>(), name, description) {
    val calls: MutableList<Pair<A, ToolCallMetadata>> = mutableListOf()

    override suspend fun execute(args: A, metadata: ToolCallMetadata): String {
        calls += args to metadata
        return answer(args)
    }

    override fun encodeResultToString(result: String, serializer: JSONSerializer): String = result
}

fun weatherTool(answer: suspend (CityArgs) -> String = { "sunny in ${it.city}" }): RecordingTool<CityArgs> =
    RecordingTool(typeToken<CityArgs>(), "weather", "Current weather for a city", answer)

fun bookTool(answer: suspend (BookingArgs) -> String = { "booked ${it.seats} on ${it.flight}" }): RecordingTool<BookingArgs> =
    RecordingTool(typeToken<BookingArgs>(), "book", "Book seats on a flight", answer)

/** The common Koog tool shape: a [SimpleTool], whose `execute(args)` never sees metadata. */
class EchoTool : SimpleTool<CityArgs>(typeToken<CityArgs>(), "echo", "Echoes the city") {
    override suspend fun execute(args: CityArgs): String = "echo ${args.city}"
}
