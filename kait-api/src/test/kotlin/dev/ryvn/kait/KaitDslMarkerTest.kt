package dev.ryvn.kait

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class NamedSurfaceMiddleware : AgentMiddleware<Unit>

private class RenamedSurfaceMiddleware : AgentMiddleware<Unit> {
    override val middlewareName: String = "renamed"
}

class KaitDslMarkerTest {
    @Test
    fun `KaitDsl marks every builder receiver`() {
        for (builder in listOf(
            AgentBuilder::class.java,
            MiddlewareBuilder::class.java,
            ToolsBuilder::class.java,
            ModelTurn::class.java,
        )) {
            assertTrue(
                builder.isAnnotationPresent(KaitDsl::class.java),
                "${builder.simpleName} must carry @KaitDsl",
            )
        }
    }

    @Test
    fun `middlewareName defaults to the class simple name and can be overridden`() {
        assertEquals("NamedSurfaceMiddleware", NamedSurfaceMiddleware().middlewareName)
        assertEquals("renamed", RenamedSurfaceMiddleware().middlewareName)
    }
}
