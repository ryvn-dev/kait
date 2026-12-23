package rehearsal

import dev.ryvn.kait.Message
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.KaitConfig
import dev.ryvn.kait.middleware.AgentListener
import dev.ryvn.kait.middleware.ModelCallRecord
import dev.ryvn.kait.middleware.listenerMiddleware
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.OpenAiChatModel
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking

val kaitModules: Map<String, Class<*>> = mapOf(
    "dev.ryvn.kait.api" to Message::class.java,
    "dev.ryvn.kait.core" to InMemoryCheckpointer::class.java,
    "dev.ryvn.kait.middleware" to AgentListener::class.java,
    "dev.ryvn.kait.openai" to OpenAiChatModel::class.java,
    "dev.ryvn.kait.ktor" to KaitConfig::class.java,
    "dev.ryvn.kait.test" to FakeModel::class.java,
)

fun runPublishedAgent(): String = runBlocking {
    val model = FakeModel.scripted("Hello from the published POMs.")
    var modelCalls = 0
    val listener = object : AgentListener<Unit> {
        override suspend fun onModelCall(call: ModelCallRecord, context: Unit) {
            modelCalls++
        }
    }
    val agent = createAgent {
        this.model = model
        middleware { use(listenerMiddleware(listener)) }
    }
    val text = agent.invoke("Hi").text
    check(modelCalls == 1) { "The listener saw $modelCalls model calls, expected 1." }
    OpenAiChatModel(apiKey = ApiKey("test-key"), model = "gpt-test").close()
    check(Kait.key.name.isNotEmpty())
    text
}

fun main() {
    val own = ModuleProbe::class.java.module
    check(own.isNamed && own.name == "kait.rehearsal") { "The rehearsal runs on the class path (module ${own.name}); start it with -m kait.rehearsal/rehearsal.RehearsalKt." }
    val wrong = kaitModules.mapNotNull { (expected, type) ->
        if (type.module.name == expected) null else "${type.name} is in module ${type.module.name ?: "unnamed"}, expected $expected"
    }
    check(wrong.isEmpty()) { wrong.joinToString("\n") }
    val umbrella = ModuleLayer.boot().findModule("dev.ryvn.kait")
    check(umbrella.isPresent) { "The kait jar is not on the module path as dev.ryvn.kait." }
    println("Module path, Java ${Runtime.version().feature()}: ${runPublishedAgent()} Modules: ${(kaitModules.keys + "dev.ryvn.kait").sorted().joinToString()}")
}

private object ModuleProbe
