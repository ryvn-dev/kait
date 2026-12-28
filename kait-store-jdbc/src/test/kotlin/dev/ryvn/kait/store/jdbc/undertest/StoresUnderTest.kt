@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc.undertest

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.store.jdbc.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.store.jdbc.JdbcFileStore
import dev.ryvn.kait.store.jdbc.ScramblingCodec
import dev.ryvn.kait.store.jdbc.StoredContent
import dev.ryvn.kait.store.jdbc.StoredContentCodec
import dev.ryvn.kait.store.jdbc.StoredPlace
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.time.Clock
import javax.sql.DataSource

// The stores of a test that also runs in the task testWithCodec, where each of them writes through a codec. The functions
// have the names and parameters of the constructors, so a test class takes part with an import and the tag.

/** The tag of the test classes that testWithCodec runs again. */
internal const val ALSO_WITH_CODEC = "also-with-codec"

/** The tag of a test in such a class that measures a column of content with SQL, and so only means something without a codec. */
internal const val READS_PLAIN_COLUMNS = "reads-plain-columns"

/** The property of the task testWithCodec, which a test hands to a process it starts. */
internal const val CODEC_PROPERTY = "kait.test.codec"

internal val codecUnderTest: StoredContentCodec? = if (System.getProperty(CODEC_PROPERTY) == "true") ScramblingCodec() else null

/** What a test read with SQL from [column] of [table], in the row with [key], as the store under test reads it. */
internal fun plainText(stored: String, table: String, column: String, vararg key: String): String =
    StoredContent(codecUnderTest) { it.table }.decode(stored, StoredPlace(table, column, key.toList()))

internal fun JdbcExecutionStore(
    dataSource: DataSource,
    dialect: JdbcDialect,
    tablePrefix: String = "kait_",
    clock: Clock? = null,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
): JdbcExecutionStore = JdbcExecutionStore(dataSource, dialect, tablePrefix, clock, dispatcher, codecUnderTest)

internal fun JdbcConversationStore(
    dataSource: DataSource,
    dialect: JdbcDialect,
    tableName: String = "kait_conversations",
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    maxMessages: Int = Int.MAX_VALUE,
): JdbcConversationStore = JdbcConversationStore(dataSource, dialect, tableName, dispatcher, maxMessages, codecUnderTest)

internal fun JdbcFileStore(
    dataSource: DataSource,
    dialect: JdbcDialect,
    tablePrefix: String = "kait_",
    clock: Clock = Clock.systemUTC(),
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
): JdbcFileStore = JdbcFileStore(dataSource, dialect, tablePrefix, clock, dispatcher, codecUnderTest)
