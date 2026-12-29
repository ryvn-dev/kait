package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.leases.RunLeasesRefusalContract
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import org.junit.jupiter.api.Tag

@Tag(ALSO_WITH_CODEC)
class SqliteRunLeasesRefusalTest : RunLeasesRefusalContract(SqliteRunLeasesTest())

@Tag(ALSO_WITH_CODEC)
class PostgresRunLeasesRefusalTest : RunLeasesRefusalContract(PostgresRunLeasesTest())
