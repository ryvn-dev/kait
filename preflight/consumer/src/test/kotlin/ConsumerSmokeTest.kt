import dev.ryvn.kait.AgentListener
import dev.ryvn.kait.ModelCallRecord
import dev.ryvn.kait.createAgent
import dev.ryvn.kait.listenerMiddleware
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
