@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import javax.sql.DataSource

class SqliteConversationStoreContractTest : JdbcConversationStoreContract() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-store").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tableName: String = "kait_conversations"

    override fun newDataSource(): DataSource =
        SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "store.db").path}" }

    override fun disposeStore() {
        directory.deleteRecursively()
    }
}
