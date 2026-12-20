package rehearsal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ClassPathTest {
    @Test
    fun publishedArtifactsResolvedFromPomsRunAnAgentOnTheClassPath() {
        assertFalse(fakeModelModule.isNamed)
        assertEquals("Hello from the published POMs.", runPublishedAgent())
    }
}

private val fakeModelModule = kaitModules.getValue("dev.ryvn.kait.test").module
