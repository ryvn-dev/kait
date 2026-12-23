package dev.ryvn.kait.tools.sheets

import java.math.BigDecimal
import kotlin.math.abs

/** What a cell holds: [value] is a Long, a Double, a Boolean, or the text of the other kinds. */
internal class Cell(val kind: Kind, val value: Any) {
    enum class Kind(val label: String) {
        Integer("integer"),
        Decimal("decimal"),
        Text("text"),
        Boolean("boolean"),
        Date("date"),
        Error("error"),
        NotStored("formula without a stored value"),
    }

    val isValue: Boolean get() = kind != Kind.Error && kind != Kind.NotStored

    override fun toString(): String = value.toString()

    companion object {
        val NOT_STORED = Cell(Kind.NotStored, "[formula without a stored value]")

        fun text(text: String): Cell? = if (text.isEmpty()) null else Cell(Kind.Text, text)

        /** A number of a workbook, which are doubles; one written with more digits than those hold stays text. */
        fun number(text: String): Cell? {
            if (!WORKBOOK_NUMBER.matches(text)) return null
            text.removePrefix("+").toLongOrNull()?.let { return Cell(Kind.Integer, it) }
            val digits = text.substringBefore('e').substringBefore('E').filter(Char::isDigit).trim('0')
            val double = text.toDouble()
            return if (digits.length > DOUBLE_DIGITS || double.isInfinite()) Cell(Kind.Text, text) else of(double)
        }

        /** [text] of a CSV file as a number, or null when it is none or a number would not hold all of it. */
        fun numberIn(text: String): Cell? {
            val number = text.trim()
            if (number.length > MAX_NUMBER_LENGTH || !PLAIN_NUMBER.matches(number)) return null
            number.toLongOrNull()?.let { return Cell(Kind.Integer, it) }
            val double = number.toDouble()
            if (double.isInfinite() || BigDecimal(number).compareTo(BigDecimal(double.toString())) != 0) return null
            return if ('.' in number || abs(double) > EXACT_IN_DOUBLE) Cell(Kind.Decimal, double) else of(double)
        }

        private fun of(double: Double): Cell =
            if (double % 1.0 == 0.0 && abs(double) <= EXACT_IN_DOUBLE) Cell(Kind.Integer, double.toLong()) else Cell(Kind.Decimal, double)
    }
}

/** The largest whole number below which a double holds every other one too. */
internal const val EXACT_IN_DOUBLE = 9_007_199_254_740_992

private const val DOUBLE_DIGITS = 17
private const val MAX_NUMBER_LENGTH = 40
private val WORKBOOK_NUMBER = Regex("[-+]?(\\d+\\.?\\d*|\\.\\d+)([eE][-+]?\\d{1,4})?")

/** No leading zero or plus, and an exponent only beside a fraction or a sign: `007`, `+49` and `12e5` are codes, not numbers. */
private val PLAIN_NUMBER = Regex("-?(0|[1-9]\\d*)(\\.\\d+([eE][-+]?\\d{1,4})?|[eE][-+]\\d{1,4})?")

/** The names of a sheet's columns, by the header [row] and the rules for a missing and a repeated name. */
internal class Header(private val row: List<Cell?>) {
    private val used = mutableSetOf<String>()
    private val names = mutableListOf<String>()

    val width: Int get() = row.size

    /** What the header says for the column at [position], shortened; empty when it says nothing. */
    fun written(position: Int): String =
        row.getOrNull(position)?.takeIf { it.isValue }?.toString()?.replace(BLANKS, " ")?.trim()?.safeTake(MAX_NAME_CHARACTERS).orEmpty()

    /** The names of the first [width] columns; they do not depend on how many are asked for. */
    fun names(width: Int): List<String> {
        while (names.size < width) names += unusedName(written(names.size).ifEmpty { "column_${names.size + 1}" }, used)
        return names.subList(0, width).toList()
    }
}

/** [name], or with `_2`, `_3` ... behind it when [used] has it in any case; adds what it returns. */
internal fun unusedName(name: String, used: MutableSet<String>): String =
    generateSequence(1) { it + 1 }.map { if (it == 1) name else "${name}_$it" }.first { used.add(it.lowercase()) }

private val BLANKS = Regex("[\\s\\p{Cc}]+")
private const val MAX_NAME_CHARACTERS = 100

internal fun String.safeTake(characters: Int): String = when {
    length <= characters -> this
    characters > 0 && this[characters - 1].isHighSurrogate() -> take(characters - 1)
    else -> take(characters)
}

/** What all rows of a sheet say of one column. */
internal class Column(private val typed: Boolean, private val maxExamples: Int) {
    private val counts = LongArray(Cell.Kind.entries.size)
    private var beyondDouble = false
    private val seen = linkedSetOf<Any>()

    /** The first different values, long texts cut. */
    val examples: List<Any> get() = seen.toList()

    fun add(cell: Cell) {
        val judged = if (typed) cell else Cell.numberIn(cell.toString()) ?: cell
        counts[judged.kind.ordinal]++
        if (judged.kind == Cell.Kind.Integer && abs(judged.value as Long) > EXACT_IN_DOUBLE) beyondDouble = true
        if (seen.size < maxExamples && cell.isValue) {
            seen += (cell.value as? String)?.let { if (it.length > MAX_EXAMPLE) "${it.safeTake(MAX_EXAMPLE)}..." else it } ?: cell.value
        }
    }

    val values: Long get() = Cell.Kind.entries.filter { it != Cell.Kind.Error && it != Cell.Kind.NotStored }.sumOf(::count)

    fun count(kind: Cell.Kind): Long = counts[kind.ordinal]

    val type: Type
        get() {
            val kinds = Cell.Kind.entries.filter { it != Cell.Kind.Error && it != Cell.Kind.NotStored && count(it) > 0 }
            return when {
                kinds.isEmpty() -> Type.Empty
                kinds.size == 1 -> Type.valueOf(kinds.single().name)
                kinds == listOf(Cell.Kind.Integer, Cell.Kind.Decimal) -> if (beyondDouble) Type.Mixed else Type.Decimal
                !typed -> Type.Text
                else -> Type.Mixed
            }
        }

    enum class Type(val label: String, val sql: String) {
        Integer("integer", "INTEGER"),
        Decimal("decimal", "REAL"),
        Text("text", "TEXT"),
        Boolean("boolean", "INTEGER"),
        Date("date", "TEXT"),
        Mixed("mixed", "ANY"),
        Empty("empty", "ANY"),
    }

    private companion object {
        const val MAX_EXAMPLE = 60
    }
}

/** The header and the columns of [sheet], from every row of it; null when it holds no value. */
internal class Survey(val header: Header, val columns: List<Column>, val rows: Long) {
    val names: List<String> get() = header.names(columns.size)

    companion object {
        fun of(source: SheetSource, sheet: Sheet, budget: Budget, examples: Int = 0): Survey? {
            val columns = mutableListOf<Column>()
            var rows = 0L
            fun widen(width: Int) {
                while (columns.size < width) columns += Column(source.typed, examples)
            }
            val header = budget.before {
                source.table(sheet) { row ->
                    budget.requireRows(++rows)
                    widen(row.size)
                    row.forEachIndexed { position, cell -> if (cell != null) columns[position].add(cell) }
                    true
                }
            } ?: return null
            widen(header.width)
            return Survey(header, columns, rows)
        }
    }
}
