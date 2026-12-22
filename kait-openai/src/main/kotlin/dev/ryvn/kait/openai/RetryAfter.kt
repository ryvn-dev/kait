package dev.ryvn.kait.openai

import java.math.RoundingMode
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private val SHORT_DAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
private val LONG_DAYS = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
private val MONTH = MONTHS.joinToString("|", "(", ")")
private const val TIME = "([0-9]{2}):([0-9]{2}):([0-9]{2})"
private val DELAY = Regex("[0-9]+([.][0-9]+)?")
private val IMF_FIXDATE = Regex("${SHORT_DAYS.joinToString("|", "(", ")")}, ([0-9]{2}) $MONTH ([0-9]{4}) $TIME GMT")
private val RFC_850_DATE = Regex("${LONG_DAYS.joinToString("|", "(", ")")}, ([0-9]{2})-$MONTH-([0-9]{2}) $TIME GMT")
private val ASCTIME_DATE = Regex("${SHORT_DAYS.joinToString("|", "(", ")")} $MONTH ( [0-9]|[0-9]{2}) $TIME ([0-9]{4})")

/**
 * The wait a provider asks for: a readable `retry-after-ms`, a delay in milliseconds, before `Retry-After`, as the
 * official OpenAI clients read them.
 */
internal fun requestedWait(retryAfterMs: List<String>?, retryAfter: List<String>?, now: Instant = Instant.now()): Duration? =
    retryAfterMs?.singleOrNull()?.trim(' ', '\t')?.takeIf(DELAY::matches)?.let { delay(it, 1) }
        ?: parseRetryAfterHeader(retryAfter, now)

/**
 * The wait a `Retry-After` header asks for, from all its values: null unless there is exactly one, which [parseRetryAfter]
 * reads.
 */
internal fun parseRetryAfterHeader(values: List<String>?, now: Instant = Instant.now()): Duration? =
    values?.singleOrNull()?.let { parseRetryAfter(it, now) }

/**
 * The wait one `Retry-After` value asks for (RFC 9110, section 10.2.3), or null when it is neither form: delay
 * seconds in ASCII digits, with the decimals some providers send, saturating at [Duration.INFINITE], or an HTTP date in the IMF-fixdate, RFC 850 or asctime
 * form, in English and GMT, on a real calendar day whose weekday matches, which gives the time until [now] reaches it,
 * rounded up to the millisecond, and zero for a date already past.
 */
internal fun parseRetryAfter(value: String?, now: Instant = Instant.now()): Duration? {
    val text = value?.trim(' ', '\t') ?: return null
    if (DELAY.matches(text)) return delay(text, 1_000)
    val date = httpDate(text, now) ?: return null
    val until = java.time.Duration.between(now, date)
    if (until.isNegative || until.isZero) return Duration.ZERO
    val millis = until.seconds * 1_000 + (until.nano + 999_999) / 1_000_000
    return millis.milliseconds
}

/** [text], a decimal number of units of [unitMillis] milliseconds, rounded up to the millisecond. */
private fun delay(text: String, unitMillis: Long): Duration {
    val millis = text.toBigDecimal().multiply(unitMillis.toBigDecimal()).setScale(0, RoundingMode.CEILING)
    return if (millis > Long.MAX_VALUE.toBigDecimal()) Duration.INFINITE else millis.toLong().milliseconds
}

private fun httpDate(text: String, now: Instant): Instant? {
    IMF_FIXDATE.matchEntire(text)?.destructured?.let { (day, date, month, year, hour, minute, second) ->
        return instant(SHORT_DAYS.indexOf(day), year.toInt(), month, date.toInt(), hour, minute, second)
    }
    RFC_850_DATE.matchEntire(text)?.destructured?.let { (day, date, month, year, hour, minute, second) ->
        return instant(LONG_DAYS.indexOf(day), fullYear(year.toInt(), now), month, date.toInt(), hour, minute, second)
    }
    ASCTIME_DATE.matchEntire(text)?.destructured?.let { (day, month, date, hour, minute, second, year) ->
        return instant(SHORT_DAYS.indexOf(day), year.toInt(), month, date.trim().toInt(), hour, minute, second)
    }
    return null
}

// RFC 9110 reads a two-digit year more than 50 years ahead as the latest past year with the same last two digits.
private fun fullYear(twoDigits: Int, now: Instant): Int {
    val current = now.atOffset(ZoneOffset.UTC).year
    val year = current - current % 100 + twoDigits
    return when {
        year > current + 50 -> year - 100
        year < current - 50 -> year + 100
        else -> year
    }
}

private fun instant(weekday: Int, year: Int, month: String, day: Int, hour: String, minute: String, second: String): Instant? = try {
    val date = LocalDate.of(year, MONTHS.indexOf(month) + 1, day)
    val time = LocalTime.of(hour.toInt(), minute.toInt(), second.toInt())
    if (date.dayOfWeek.ordinal != weekday) null else LocalDateTime.of(date, time).toInstant(ZoneOffset.UTC)
} catch (_: DateTimeException) {
    null
}
