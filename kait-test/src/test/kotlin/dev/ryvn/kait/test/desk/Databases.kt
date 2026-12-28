package dev.ryvn.kait.test.desk

import org.sqlite.SQLiteDataSource
import java.nio.file.Files
import javax.sql.DataSource

/** A new SQLite file with booking b1 and an empty table of requests. */
fun newDatabase(): DataSource {
    val file = Files.createTempFile("desk", ".db").toFile().apply { deleteOnExit() }
    val database = SQLiteDataSource().apply { url = "jdbc:sqlite:$file" }
    database.connection.use { connection ->
        connection.createStatement().use {
            it.executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY, status TEXT NOT NULL)")
            it.executeUpdate("INSERT INTO bookings VALUES ('b1', 'booked')")
            it.executeUpdate("CREATE TABLE requests (id TEXT NOT NULL)")
        }
    }
    return database
}

/** The ids that are committed in the table of requests, in order. */
fun DataSource.requests(): List<String> = connection.use { connection ->
    connection.createStatement().use { statement ->
        statement.executeQuery("SELECT id FROM requests ORDER BY rowid").use { row -> buildList { while (row.next()) add(row.getString(1)) } }
    }
}
