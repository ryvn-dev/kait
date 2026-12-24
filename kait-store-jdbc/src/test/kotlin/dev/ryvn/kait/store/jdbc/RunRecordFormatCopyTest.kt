package dev.ryvn.kait.store.jdbc

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals

class RunRecordFormatCopyTest {
    @Test
    fun `the format the store writes is kait-core's, line for line but the package`() = assertCopied("RunRecordFormat.kt")

    @Test
    fun `the columns the store keeps of a step are kait-core's, line for line but the package`() = assertCopied("StepColumns.kt")

    @Test
    fun `what the store holds of a tool's limit is read as kait-core reads it, line for line but the package`() = assertCopied("LimitHolds.kt")

    @Test
    fun `the rules of a request to stop are kait-core's, line for line but the package`() = assertCopied("StopRequests.kt")

    private fun assertCopied(file: String) {
        val core = File("../kait-core/src/main/kotlin/dev/ryvn/kait/core/$file").readText()
        val store = File("src/main/kotlin/dev/ryvn/kait/store/jdbc/$file").readText()
        assertEquals(core.replaceFirst("package dev.ryvn.kait.core\n", "package dev.ryvn.kait.store.jdbc\n"), store)
    }
}
