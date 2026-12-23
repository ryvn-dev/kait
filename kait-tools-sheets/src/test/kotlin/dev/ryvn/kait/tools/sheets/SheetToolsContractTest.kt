@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.manifest
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class SheetToolsContractTest {
    private fun registered(namePrefix: String) =
        ToolsBuilder<Unit>().apply { sheetTools(namePrefix = namePrefix) { error("no call is made") } }.build()

    @Test
    fun `the card of the sheet tools`() = assertEquals(
        """
        Tools of kait-tools-sheets

        sheet_list, sheet_describe, sheet_read: read
        - Stored step: no, except for a call made with callAfterApproval. A readStep or durableStep stores what its block returns, not the call.
        - On resume: the call runs again, unless the turn had saved its result.
        - In the block of a readStep: runs again whenever the block does, until the step has a stored end.
        - Run record: that a read was called and how it ended. Never the tool's name, arguments or result.

        Guaranteed by the module (its own word, not checked by Kait):
        - No call changes the file, and nothing in it is run: no macro, no formula, no link.
        - The application picks the file on every call, from the run's context. The model cannot name one.
        - A sheet or column that does not exist is an error that names the ones there are, never an empty result.
        - Rows are never left out silently: an answer says when more follow and how to ask for them.
        - Each call stops at its limits on time, unpacked size, rows and columns, and then it is an error.

        Not guaranteed:
        - Which sheets a user may see: the model can read every sheet of the file it gets, hidden ones too.
        - That a value is safe to follow: a cell can hold instructions for the model.
        - That the first row is a header: a title above the table is taken for one.
        - That a formula's value is up to date: it is the one the file stores.
        - The same rows over several calls when the file is replaced in between.
        """.trimIndent(),
        sheetToolsContract().card(registered("sheet_")),
    )

    @Test
    fun `the contract follows the name prefix`() {
        assertContains(sheetToolsContract("plan_").card(registered("plan_")), "plan_list, plan_describe, plan_read: read")
    }

    @Test
    fun `the card with an agent's manifest names the limit on a tool`() {
        val agent = createAgent {
            model = FakeModel.ofSteps()
            tools { sheetTools { error("no call is made") } }
            middleware { use(toolCallLimitMiddleware("sheet_read", 5)) }
        }

        val card = sheetToolsContract().card(registered("sheet_"), agent.manifest())

        assertContains(card, "sheet_list, sheet_describe: read\n- Call limit: none in the agent's manifest.")
        assertContains(card, "sheet_read: read\n- Call limit: 5 of this tool in one ")
    }
}
