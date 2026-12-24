package dev.ryvn.kait.tools.sheets

import java.time.LocalDate
import java.time.LocalTime
import kotlin.math.roundToLong

/** A number format that shows a number of days as a date, a time or both, or as [elapsed] time. */
internal class DateFormat private constructor(private val time: Boolean, private val elapsed: Boolean) {

    /**
     * [serial] as ISO text: a date without a time of day as `2024-01-31` unless the format shows a time, less than one
     * day as `10:30:00`, elapsed time as hours, minutes and seconds. Null when it is no date the format can hold.
     */
    fun text(serial: Double, systemOf1904: Boolean): String? {
        if (serial < 0 || serial >= DAYS_TO_YEAR_10000 - (if (systemOf1904) DAYS_FROM_1900_TO_1904 else 0)) return null
        val milliseconds = (serial * MILLISECONDS_A_DAY).roundToLong()
        if (elapsed) {
            val rest = LocalTime.ofNanoOfDay(milliseconds % MILLISECONDS_AN_HOUR * NANOSECONDS)
            return "${(milliseconds / MILLISECONDS_AN_HOUR).toString().padStart(2, '0')}:${clock(rest).substringAfter(':')}"
        }
        val day = milliseconds / MILLISECONDS_A_DAY
        val clock = LocalTime.ofNanoOfDay(milliseconds % MILLISECONDS_A_DAY * NANOSECONDS)
        if (day == 0L && (time || clock != LocalTime.MIDNIGHT)) return clock(clock)
        val date = when {
            systemOf1904 -> LocalDate.of(1904, 1, 1).plusDays(day).toString()
            // The 1900 system counts a 29 February 1900 that never was, as day 60.
            day == 60L -> "1900-02-29"
            else -> LocalDate.of(1899, 12, if (day < 60) 31 else 30).plusDays(day).toString()
        }
        return if (time || clock != LocalTime.MIDNIGHT) "${date}T${clock(clock)}" else date
    }

    private fun clock(time: LocalTime): String = if (time.second == 0 && time.nano == 0) "$time:00" else "$time"

    companion object {
        private const val MILLISECONDS_A_DAY = 86_400_000L
        private const val MILLISECONDS_AN_HOUR = 3_600_000L
        private const val NANOSECONDS = 1_000_000L
        private const val MAX_CODE = 255
        private const val DAYS_FROM_1900_TO_1904 = 1_462
        private const val DAYS_TO_YEAR_10000 = 2_958_466.0
        private val DATE = DateFormat(time = false, elapsed = false)
        private val TIME = DateFormat(time = true, elapsed = false)
        private val ELAPSED = DateFormat(time = true, elapsed = true)

        /** What a format code says besides its letters: quoted and escaped text, padding, and conditions or colours. */
        private val LITERAL = Regex("\"[^\"]*\"?|\\\\.|_.|\\*.|\\[(?![hms]+])[^]]*]", RegexOption.IGNORE_CASE)
        private val ELAPSED_PART = Regex("\\[[hms]+]", RegexOption.IGNORE_CASE)

        /** The formats every workbook has without saying so, among them the East Asian dates. */
        fun builtIn(id: Int): DateFormat? = when (id) {
            in 14..17, in 27..31, 36, in 50..54, 57, 58 -> DATE
            in 18..22, in 32..35, 45, 47, 55, 56 -> TIME
            46 -> ELAPSED
            else -> null
        }

        fun of(code: String): DateFormat? {
            val first = code.take(MAX_CODE).replace(LITERAL, "").substringBefore(';')
            if (ELAPSED_PART.containsMatchIn(first)) return ELAPSED
            val letters = first.lowercase()
            if ("general" in letters) return null
            return when {
                'h' in letters || 's' in letters -> TIME
                'y' in letters || 'd' in letters || 'm' in letters -> DATE
                else -> null
            }
        }
    }
}
