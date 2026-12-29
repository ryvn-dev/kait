@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.write

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.WriteOutcome
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.store.jdbc.transactionStep
import dev.ryvn.kait.store.jdbc.transactionStepIn
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.support.registerBean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DataSourceUtils
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.transaction.annotation.Transactional
import org.sqlite.SQLiteDataSource
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Credits, a table of the application in the database that also holds the tables of the store. */
class Credits(private val dataSource: DataSource, private val store: JdbcExecutionStore) {
    // region own-transaction
    suspend fun credit(order: String, cents: Long): WriteOutcome<Int> =
        store.transactionStep("credit-$order", "credit", boundTo = "$cents cents") { connection ->
            connection.prepareStatement("INSERT INTO credits (order_id, cents) VALUES (?, ?)").use {
                it.setString(1, order)
                it.setLong(2, cents)
                it.executeUpdate()
            }
        }
    // endregion

    // region callers-transaction
    fun creditInYours(order: String, cents: Long): WriteOutcome<Int> = try {
        creditOnce(order, cents)
    } catch (notKnown: CreditNotKnown) {
        try {
            creditOnce(order, cents) // finds the credit when it was stored, and makes it when it was not
        } catch (_: Exception) {
            throw notKnown
        }
    }

    private fun creditOnce(order: String, cents: Long): WriteOutcome<Int> = dataSource.connection.use { connection ->
        connection.autoCommit = false
        val outcome = try {
            store.transactionStepIn(connection, "credit-$order", "credit", boundTo = "$cents cents") {
                insertCredit(connection, order, cents)
            }
        } catch (failure: Exception) {
            connection.rollback()
            throw failure
        }
        try {
            connection.commit()
        } catch (failure: SQLException) {
            throw CreditNotKnown(order, failure)
        }
        outcome
    }

    class CreditNotKnown(order: String, cause: SQLException) :
        Exception("It is not known whether the credit of order $order was stored. Send the same request again.", cause)
    // endregion

    private fun insertCredit(connection: Connection, order: String, cents: Long): Int =
        connection.prepareStatement("INSERT INTO credits (order_id, cents) VALUES (?, ?)").use {
            it.setString(1, order)
            it.setLong(2, cents)
            it.executeUpdate()
        }
}

// region spring
open class CreditService(private val dataSource: DataSource, private val jdbc: JdbcTemplate, private val store: JdbcExecutionStore) {
    @Transactional(rollbackFor = [Exception::class]) // without it Spring commits after a checked exception
    open fun credit(order: String, cents: Long): WriteOutcome<Int> {
        val connection = DataSourceUtils.getConnection(dataSource) // the one this transaction is on
        return store.transactionStepIn(connection, "credit-$order", "credit", boundTo = "$cents cents") {
            jdbc.update("INSERT INTO credits (order_id, cents) VALUES (?, ?)", order, cents)
        }
    }
}
// endregion

/** A method that goes on after the step, in the same transaction, and may fail there. */
open class CreditAndMail(private val credits: CreditService, private val jdbc: JdbcTemplate) {
    @Transactional
    open fun creditAndMail(order: String, address: String?): WriteOutcome<Int> =
        credits.credit(order, 1900).also { jdbc.update("INSERT INTO mails (address) VALUES (?)", address) }

    @Transactional(rollbackFor = [Exception::class])
    open fun creditAndPrint(order: String): WriteOutcome<Int> = credits.credit(order, 1900).also { throw IOException("no paper") }
}

@Configuration
@EnableTransactionManagement
open class Transactions {
    @Bean
    open fun transactionManager(dataSource: DataSource) = DataSourceTransactionManager(dataSource)
}

class OwnTransactionTest {
    @TempDir
    lateinit var directory: File

    private fun database(): DataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "app.db").path}" }

    private fun createTables(dataSource: DataSource) = JdbcTemplate(dataSource).run {
        execute("CREATE TABLE credits (order_id TEXT NOT NULL, cents INTEGER NOT NULL)")
        execute("CREATE TABLE mails (address TEXT NOT NULL)")
    }

    private fun credited(dataSource: DataSource): Int =
        JdbcTemplate(dataSource).queryForObject("SELECT count(*) FROM credits WHERE order_id = '42'", Int::class.javaObjectType)!!

    @Test
    fun `the credit and its record are one commit in both forms`() = runBlocking {
        val dataSource = database().also(::createTables)
        val credits = Credits(dataSource, JdbcExecutionStore(dataSource, JdbcDialect.Sqlite).also { it.createSchema() })

        assertEquals(WriteOutcome.Done(1, repeated = false), credits.credit("42", 1900))
        assertEquals(WriteOutcome.Done(1, repeated = true), credits.creditInYours("42", 1900))
        assertEquals(1, credited(dataSource))
        assertEquals(WriteOutcome.Done(1, repeated = false), credits.creditInYours("43", 1900))
    }

    /** Plays [history] on one credit in the caller's transaction, and returns what each request was told in it. */
    private fun toldIn(history: String): List<Result<WriteOutcome<Int>>> = runBlocking {
        val told = mutableListOf<Result<WriteOutcome<Int>>>()
        lateinit var file: DataSource
        verifyWrites(
            createStore = { clock ->
                told.clear() // of the run before, which had no fault
                file = newDatabase()
                JdbcExecutionStore(file, JdbcDialect.Sqlite, clock = clock).also { it.createSchema() }
            },
            app = { Credits(system.database(file, rows = "SELECT order_id FROM credits"), JdbcExecutionStore(file, JdbcDialect.Sqlite, clock = clock)) },
            replay = listOf(history),
            budget = 0,
        ) {
            call("credit") { credits -> runCatching { credits.creditInYours("42", cents = 1900) }.also { told += it }.getOrThrow() }
        }
        told
    }

    @Test
    fun `a credit whose commit lost its answer is found by the same call and not reported as failed`() {
        assertEquals(WriteOutcome.Done(1, repeated = true), toldIn("lost@commit#1").single().getOrThrow())
    }

    @Test
    fun `a credit whose commit never arrived is made by the second call`() {
        assertEquals(WriteOutcome.Done(1, repeated = false), toldIn("unsent@commit#1").single().getOrThrow())
    }

    @Test
    fun `a credit whose commit fails twice is reported as not known, and the next request makes it`() {
        val (first, next) = toldIn("unsent@commit#1 + unsent@commit#2")
        assertFailsWith<Credits.CreditNotKnown> { first.getOrThrow() }
        assertEquals(WriteOutcome.Done(1, repeated = false), next.getOrThrow())
    }

    @Test
    fun `a Spring transaction that is rolled back takes the record with it`() = runBlocking {
        val dataSource = database().also(::createTables)
        val store = JdbcExecutionStore(dataSource, JdbcDialect.Sqlite).also { it.createSchema() }
        AnnotationConfigApplicationContext().use { spring ->
            spring.registerBean<DataSource> { dataSource }
            spring.registerBean { JdbcTemplate(dataSource) }
            spring.registerBean { CreditService(dataSource, spring.getBean(JdbcTemplate::class.java), store) }
            spring.registerBean { CreditAndMail(spring.getBean(CreditService::class.java), spring.getBean(JdbcTemplate::class.java)) }
            spring.register(Transactions::class.java)
            spring.refresh()
            val service = spring.getBean(CreditAndMail::class.java)

            assertFailsWith<RuntimeException> { service.creditAndMail("42", address = null) }
            assertFailsWith<IOException> { service.creditAndPrint("42") }
            assertEquals(0 to null, credited(dataSource) to store.loadRun("credit-42"))
            assertEquals(WriteOutcome.Done(1, repeated = false), service.creditAndMail("42", "ann@example.com"))
            assertEquals(WriteOutcome.Done(1, repeated = true), service.creditAndMail("42", "ann@example.com"))
            assertEquals(1, credited(dataSource))
        }
        val outside = assertFailsWith<KaitConfigurationException> { CreditService(dataSource, JdbcTemplate(dataSource), store).credit("43", 1900) }
        assertEquals("KAIT-E257", outside.code)
    }

    // region verify-own
    @Test
    fun `no credit is written twice`() = runBlocking {
        lateinit var file: DataSource
        verifyWrites(
            createStore = { clock ->
                file = newDatabase()
                JdbcExecutionStore(file, JdbcDialect.Sqlite, clock = clock).also { it.createSchema() }
            },
            app = {
                val counted = system.database(file, rows = "SELECT order_id FROM credits")
                Credits(counted, JdbcExecutionStore(counted, JdbcDialect.Sqlite, clock = clock))
            },
        ) {
            call("credit") { check(it.credit("42", cents = 1900) is WriteOutcome.Done) }
            call("the same request again") { check(it.credit("42", cents = 1900) is WriteOutcome.Done) }
        }
    }
    // endregion

    private fun newDatabase(): DataSource =
        SQLiteDataSource().apply { url = "jdbc:sqlite:${Files.createTempFile(directory.toPath(), "app", ".db")}" }.also(::createTables)
}
