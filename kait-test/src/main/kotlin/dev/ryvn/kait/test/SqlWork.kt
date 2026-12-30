package dev.ryvn.kait.test

/**
 * What the statements of one transaction do, by verb and table, such as `INSERT INTO bookings`. That is all a report gets of a
 * statement: no value that stands in its text.
 */
internal class SqlWork {
    /** How many rows a change touched, how many of its statements did not say, and how many of those the database refused. */
    private class Touched(var rows: Long = 0, var unsaid: Int = 0, var refused: Int = 0) {
        val nothing: Boolean get() = rows == 0L && unsaid == 0
        val uncounted: Boolean get() = unsaid > refused
        val some: Boolean get() = rows > 0 || uncounted
    }

    private val changed = LinkedHashMap<String, Touched>()
    private var ran = false

    /** The statements that changed something, as long as each only defines; null once one does more. */
    private var defining: List<String>? = emptyList()

    /** The text of its definitions when it did nothing besides; null otherwise. It is there to be compared, and no report gets it. */
    val definition: String? get() = defining?.ifEmpty { null }?.joinToString(";\n")

    /** Notes [sql] before it runs; it counts as a change until [ended] says that it touched no row. */
    fun runs(sql: String?) {
        ran = true
        val changes = changesOf(sql)
        changes.forEach { changed.getOrPut(it) { Touched() }.unsaid++ }
        if (changes.isNotEmpty()) defining = if (sql != null && onlyDefines(sql)) defining?.plus(sql) else null
    }

    /** Notes that the database refused [sql]; one statement changed nothing then, and of several nobody knows. */
    fun refused(sql: String?) {
        changesOf(sql).singleOrNull()?.let { changed[it] }?.let { it.refused++ }
    }

    private fun changesOf(sql: String?): List<String> = if (sql == null) listOf("a statement") else changesIn(sql)

    /** Notes what the statement [sql] gave back, which is a number of rows from `executeUpdate` and `executeBatch`. */
    fun ended(sql: String?, result: Any?) {
        val touched = sql?.takeIf(::countsItsChange)?.let(::changesIn)?.singleOrNull()?.takeIf { rowsCount.containsMatchIn(it) }?.let { changed[it] } ?: return
        val counts = when (result) {
            is Int -> listOf(result.toLong())
            is Long -> listOf(result)
            is IntArray -> result.map { it.toLong() }
            is LongArray -> result.toList()
            else -> return
        }
        if (counts.any { it < 0 }) return
        touched.rows += counts.sum()
        touched.unsaid--
    }

    /** The changes that may have touched a row, each once. */
    val changes: List<String> get() = changed.filterValues { !it.nothing }.keys.toList()

    /** Those of [changes] that are to rows of the application itself: no definition, and nothing in a table of Kait. */
    val ownRowChanges: List<String> get() = changes.filterNot { isDefinition(it) || kaitTable.containsMatchIn(it) }

    /** Each change with what a report says of its rows; null where it says nothing of them. */
    val did: Map<String, String?> get() = changed.mapValues { (change, touched) -> rowsOf(touched).takeIf { hasRows(change) } }

    /** Whether a statement may have changed a row, as far as its text and the driver say; defining a table changes none. */
    val changedRows: Boolean get() = changed.any { (change, touched) -> touched.some && !isDefinition(change) }

    /** Whether the driver counted a row that a statement changed. */
    val countedRows: Boolean get() = changed.any { (change, touched) -> touched.rows > 0 && !isDefinition(change) }

    /** Whether all that it did was in the tables that Kait makes under their usual names. */
    val onlyKait: Boolean get() = changed.isNotEmpty() && changed.keys.all(kaitTable::containsMatchIn)

    /** The changes for which the driver did not say how many rows they touched; defining a table touches none. */
    val uncounted: List<String> get() = changed.filter { (change, touched) -> touched.uncounted && !isDefinition(change) }.keys.toList()

    /** As [toString], with the number of rows, and with each change that [other] does not have the same before the rest. */
    fun besides(other: SqlWork): String {
        if (changed.isEmpty()) return toString()
        val same = other.did
        val entries = did.entries.sortedBy { (change, rows) -> change in same && same[change] == rows }
        return entries.take(SHOWN_BESIDES).joinToString { (change, rows) -> change + if (rows == null) "" else ": $rows" } +
            if (entries.size > SHOWN_BESIDES) " and ${entries.size - SHOWN_BESIDES} more" else ""
    }

    /** Not of a lease of Kait: each commit of a run moves a time up in it, and that touches the row only when a millisecond has passed. */
    private fun hasRows(change: String): Boolean = rowsCount.containsMatchIn(change) && !leases.matches(change)

    private fun rowsOf(touched: Touched): String = listOfNotNull(
        (if (touched.rows == 1L) "1 row" else "${touched.rows} rows").takeIf { touched.rows > 0 || touched.unsaid == 0 },
        "rows not counted by the driver".takeIf { touched.uncounted },
        "refused by the database".takeIf { touched.refused > 0 },
    ).joinToString(" and ")

    override fun toString(): String = when {
        changed.isEmpty() -> if (ran) "only reads" else "no statement"
        else -> changed.entries.take(SHOWN).joinToString { (change, touched) -> if (touched.nothing) "$change: 0 rows" else change } +
            if (changed.size > SHOWN) " and ${changed.size - SHOWN} more" else ""
    }

    private companion object {
        const val SHOWN = 3
        const val SHOWN_BESIDES = 8
        val rowsCount = Regex("^(INSERT|UPDATE|DELETE|MERGE|REPLACE) ")
        val kaitTable = Regex("[ .]kait_[^ .]*$")
        val leases = Regex("UPDATE (?:.*\\.)?kait_run_leases")
    }
}

private const val PART = "(?:\"[^\"]+\"|`[^`]+`|\\[[^\\]]+\\]|[\\p{L}_][\\p{L}\\p{N}_$#]*)"
private const val NAME = "($PART(?:\\s*\\.\\s*$PART)*)"

/** Text that is no part of what a statement does: comments, and the values between quotes. */
private val noise = Regex("--[^\\n]*|/\\*.*?\\*/|'(?:[^']|'')*'|(\\$[\\p{L}\\p{N}_]*\\$).*?\\1", RegexOption.DOT_MATCHES_ALL)

private fun words(text: String) = Regex(text.replace("NAME", NAME), RegexOption.IGNORE_CASE)

/** The verbs that change rows, wherever they stand in a statement that begins with WITH. */
private val rowChanges = listOf(
    "INSERT INTO" to words("\\bINSERT (?:OR [a-z]+ )?INTO NAME"),
    "DELETE FROM" to words("\\bDELETE FROM (?:ONLY )?NAME"),
    "MERGE INTO" to words("\\bMERGE INTO NAME"),
    "REPLACE INTO" to words("\\bREPLACE INTO NAME"),
    "UPDATE" to words("(?<!\\bFOR )(?<!\\bKEY )(?<!\\bDO )\\bUPDATE (?:OR [a-z]+ )?(?:ONLY )?NAME"),
)
private val otherChanges = listOf(
    "TRUNCATE" to words("^TRUNCATE (?:TABLE )?NAME"),
    "COPY" to words("^COPY NAME"),
    "CALL" to words("^(?:\\{\\s*(?:\\?\\s*=\\s*)?)?(?:CALL|EXEC|EXECUTE) NAME"),
    "SELECT INTO" to words("^SELECT .*?\\bINTO (?:(?:TEMP|TEMPORARY|UNLOGGED|TABLE) )*NAME"),
)
private val definition = words("^(CREATE|ALTER|DROP) (?:OR REPLACE )?(?:(?:TEMP|TEMPORARY|UNIQUE|UNLOGGED|MATERIALIZED|GLOBAL|LOCAL) )*([a-z]+) (?:CONCURRENTLY )?(?:IF (?:NOT )?EXISTS )?NAME")
private val firstWord = Regex("^[^\\p{L}]*(\\p{L}+)")
private val changeNothing = setOf(
    "SELECT", "VALUES", "TABLE", "WITH", "SHOW", "EXPLAIN", "DESCRIBE", "PRAGMA", "SET", "RESET", "USE", "LOCK",
    "BEGIN", "START", "SAVEPOINT", "RELEASE", "ROLLBACK", "COMMIT", "END",
)

/** Whether the number of rows that a driver gives for [sql] is that of the change it is named by: of a WITH that changes twice it is that of the last. */
private fun countsItsChange(sql: String): Boolean {
    val text = noise.replace(sql, " ").replace(Regex("\\s+"), " ")
    return !firstWord.find(text)?.groupValues?.get(1).equals("WITH", ignoreCase = true) || rowChanges.sumOf { (_, form) -> form.findAll(text).count() } == 1
}

/** What the statements in [sql] change, each once as its verb and the table, such as `UPDATE bookings`; none when they only read, as far as the text shows. */
internal fun changesIn(sql: String): List<String> = noise.replace(sql, " ").split(';').mapNotNull(::changeIn).distinct()

private fun changeIn(statement: String): String? {
    val text = statement.replace(Regex("\\s+"), " ").trim(' ', '(')
    val verb = firstWord.find(text)?.groupValues?.get(1)?.uppercase() ?: return null
    fun first(among: List<Pair<String, Regex>>): String? = among
        .mapNotNull { (what, form) -> form.find(text)?.let { it.range.first to "$what ${bareName(it.groupValues[1])}" } }
        .minByOrNull { it.first }?.second
    val known = when (verb) {
        "CREATE", "ALTER", "DROP" -> definition.find(text)?.let { "$verb ${it.groupValues[2].uppercase()} ${bareName(it.groupValues[3])}" }
        "INSERT", "UPDATE", "DELETE", "MERGE", "REPLACE", "WITH" -> first(rowChanges)
        else -> first(otherChanges)
    }
    return known ?: verb.takeIf { it !in changeNothing }
}

private val defines = Regex("^(CREATE|ALTER|DROP) ")

/** Whether [change], a verb and a name, is that of a definition. */
internal fun isDefinition(change: String): Boolean = defines.containsMatchIn(change)

/** The definitions that can take no row away, which a DROP and an ALTER TABLE can. */
private val takesNothing = Regex("^(CREATE|ALTER SESSION) ")

/** A table that is replaced, or that a query fills. */
private val movesRows = words("\\bOR REPLACE (?:[a-z]+ )?TABLE\\b|\\b(?:TABLE|MATERIALIZED VIEW) .*\\b(?:AS|SELECT)\\b")

/** Whether the statements in [sql] that change something only define, and leave every row as it is. */
internal fun onlyDefines(sql: String): Boolean =
    changesIn(sql).all(takesNothing::containsMatchIn) && !movesRows.containsMatchIn(noise.replace(sql, " ").replace(Regex("\\s+"), " "))

private fun bareName(name: String): String = name.replace(Regex("[\"`\\[\\]]"), "").replace(Regex("\\s*\\.\\s*"), ".")
