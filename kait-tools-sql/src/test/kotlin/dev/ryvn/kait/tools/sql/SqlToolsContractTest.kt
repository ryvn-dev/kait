@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sql

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolsBuilder
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class SqlToolsContractTest {
    private fun registered(namePrefix: String) =
        ToolsBuilder<Unit>().apply { sqlTools(namePrefix = namePrefix) { error("no call is made") } }.build()

    @Test
    fun `the card of the SQL tools`() = assertEquals(
        """
        Tools of kait-tools-sql

        sql_list_tables, sql_describe_table, sql_query: read
        - Stored step: no, except for a call made with callAfterApproval. A readStep or durableStep stores what its block returns, not the call.
        - On resume: the call runs again, unless the turn had saved its result.
        - In the block of a readStep: runs again whenever the block does, until the step has a stored end.
        - Run record: that a read was called and how it ended. Never the tool's name, arguments or result.

        Guaranteed by the module (its own word, not checked by Kait):
        - No call changes data: each connection is opened read-only, and a write is tried on it before it is used.
        - The application picks the database on every call, from the run's context. The model cannot name one.
        - A failed query is an error, never an empty result. An empty result says 0 rows.
        - Rows are never left out silently: an answer says when more follow and how to ask for them.

        Not guaranteed:
        - Which rows a user may see: the model can read every row of the database it gets.
        - That a value is safe to follow: a cell can hold instructions for the model.
        - The same rows over several calls: each page runs the query again.
        - An exact time limit: one call of a built-in SQL function runs on past the timeout until it returns.
        - A limit on memory or temporary disk space.
        """.trimIndent(),
        sqlToolsContract().card(registered("sql_")),
    )

    @Test
    fun `the contract follows the name prefix`() {
        assertContains(sqlToolsContract("crm_").card(registered("crm_")), "crm_list_tables, crm_describe_table, crm_query: read")
    }
}
