import dev.ryvn.kait.ContentPartSerializer
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.Message
import dev.ryvn.kait.RunOutcome
import dev.ryvn.kait.TextContentPart
import dev.ryvn.kait.UnknownContentPart
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitAgent
import dev.ryvn.kait.middleware.AgentListener
import dev.ryvn.kait.middleware.ModelCallRecord
import dev.ryvn.kait.middleware.listenerMiddleware
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.OpenAiChatModel
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConsumerSmokeTest {
    @Test
    fun publishedArtifactsRunAnAgent() = runTest {
        val model = FakeModel.scripted("Hello from the published artifacts.")
        val modelCalls = mutableListOf<ModelCallRecord>()
        val listener = object : AgentListener<Unit> {
            override suspend fun onModelCall(call: ModelCallRecord, context: Unit) {
                modelCalls += call
            }
        }
        val agent = createAgent {
            this.model = model
            middleware { use(listenerMiddleware(listener)) }
        }
        val result = agent.invoke("Hi")
        assertEquals("Hello from the published artifacts.", result.text)
        assertEquals(1, model.requests.size)
        assertEquals(1, modelCalls.size)
    }

    @Test
    fun publishedKtorRouteServesAnOpenAiAgent() = testApplication {
        var providerCalls = 0
        val providerClient = client
        application {
            val model = OpenAiChatModel(
                apiKey = ApiKey("test-key"),
                model = "gpt-test",
                baseUrl = "http://localhost/v1",
                httpClient = providerClient,
            )
            install(Kait) {
                agent = createAgent { this.model = model }
                allowAnonymous = true
            }
            routing {
                post("/v1/chat/completions") {
                    providerCalls++
                    call.respondText(
                        """{"choices":[{"message":{"role":"assistant","content":"Hello over Ktor."},"finish_reason":"stop"}]}""",
                        ContentType.Application.Json,
                    )
                }
                kaitAgent("/chat")
            }
        }
        val response = client.post("/chat") {
            contentType(ContentType.Application.Json)
            setBody("""{"message":"Hi"}""")
        }
        val body = response.bodyAsText()
        assertEquals(HttpStatusCode.OK, response.status, body)
        assertTrue(body.contains(""""text":"Hello over Ktor.""""), body)
        assertEquals(1, providerCalls)
    }

    @Test
    fun aConversationVersionConflictIsCaughtByTypeWithoutOptIn() {
        val conflict: KaitException = ConversationVersionConflictException("t1", expectedVersion = 1, actualVersion = 2)
        assertEquals("KAIT-E124", (conflict as? ConversationVersionConflictException)?.code)
        assertEquals(RunOutcome.CheckpointFailure, conflict.outcome)
    }

    @Test
    fun contentPartsSerializeWithoutOptIn() {
        val encoded = Json.encodeToString(ContentPartSerializer, TextContentPart("hi"))
        assertEquals("""{"type":"text","payload":{"text":"hi"}}""", encoded)
        val unknown = Json.decodeFromString(ContentPartSerializer, """{"type":"acme.chart","payload":{}}""")
        assertEquals(UnknownContentPart("acme.chart", JsonObject(emptyMap())), unknown)
        assertEquals(listOf(TextContentPart("hi")), Message.User("hi", listOf(TextContentPart("hi"))).parts)
    }

    @Test
    fun publishedOpenAiProviderBuildsItsDefaultClient() {
        val model = OpenAiChatModel(apiKey = ApiKey("test-key"), model = "gpt-test")
        assertEquals("openai", model.providerKind)
        model.close()
        val fromFactory: OpenAiChatModel = openAi(model = "gpt-test", apiKey = ApiKey("test-key"))
        fromFactory.close()
    }
}
