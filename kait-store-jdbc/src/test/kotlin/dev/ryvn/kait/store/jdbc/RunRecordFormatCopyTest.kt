package dev.ryvn.kait.store.jdbc

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals

class RunRecordFormatCopyTest {
    @Test
    fun `the store's run record format is kait-core's, line for line but the package`() {
        val core = File("../kait-core/src/main/kotlin/dev/ryvn/kait/core/RunRecordFormat.kt").readText()
        val store = File("src/main/kotlin/dev/ryvn/kait/store/jdbc/RunRecordFormat.kt").readText()
        assertEquals(core.replace("\npackage dev.ryvn.kait.core\n", "\npackage dev.ryvn.kait.store.jdbc\n"), store)
    }
}
