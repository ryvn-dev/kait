import dev.ryvn.kait.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ConsumerSmokeTest {
    @Test
    fun publishedArtifactsRunAnAgent() = runTest {
        val model = FakeModel.scripted("Hello from the published artifacts.")
        val agent = createAgent { this.model = model }
        val result = agent.invoke("Hi")
        assertEquals("Hello from the published artifacts.", result.text)
        assertEquals(1, model.requests.size)
    }
}
