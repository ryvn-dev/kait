package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.records.RunRecordsPauseContract
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import org.junit.jupiter.api.Tag

@Tag(ALSO_WITH_CODEC)
class SqliteRunRecordsPauseTest : RunRecordsPauseContract(SqliteRunRecordsRuntimeTest())

@Tag(ALSO_WITH_CODEC)
class PostgresRunRecordsPauseTest : RunRecordsPauseContract(PostgresRunRecordsRuntimeTest())
