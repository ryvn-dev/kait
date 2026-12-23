@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import kotlinx.coroutines.ensureActive
import java.io.EOFException
import java.nio.charset.CharacterCodingException
import java.util.zip.ZipException
import javax.xml.stream.XMLStreamException
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.TimeSource

internal class Limits(val maxBytes: Long, val maxUnpackedBytes: Long, val maxRows: Int)

internal const val MAX_COLUMNS = 2_000
internal const val MAX_CELL_CHARACTERS = 100_000

/** What one call may still use. All reading is this module's own code, so asking here often enough is what stops it. */
internal class Budget(private val limits: Limits, private val timeout: Duration, private val context: CoroutineContext) {
    private val started = TimeSource.Monotonic.markNow()
    private var spent = 0L
    private var steps = 0

    /** Counts unpacked bytes, and characters of a stored text each time a cell repeats it. */
    fun spend(amount: Int) {
        spent += amount
        if (spent > limits.maxUnpackedBytes) {
            throw overLimit("it unpacks to more than ${limits.maxUnpackedBytes} bytes")
        }
        step()
    }

    /**
     * Runs [reading], a first look at what is read again afterwards: each of the two may use what is left. When it gives
     * null there is nothing to read again, and it counts.
     */
    fun <T : Any> before(reading: () -> T?): T? {
        val spentBefore = spent
        return reading()?.also { spent = spentBefore }
    }

    fun step() {
        if (++steps % STEPS_BETWEEN_CHECKS == 0) check()
    }

    fun check() {
        context.ensureActive()
        if (started.elapsedNow() > timeout) throw overLimit("reading it took longer than $timeout")
    }

    fun requireRows(rows: Long) {
        if (rows > limits.maxRows) throw overLimit("a sheet has more than ${limits.maxRows} rows")
    }
}

private const val STEPS_BETWEEN_CHECKS = 256

internal fun overLimit(problem: String): KaitConfigurationException =
    KaitConfigurationException(OVER_LIMIT, "The uploaded file is over a limit: $problem, so it was not read further. Upload a smaller file.")

internal fun unreadable(problem: String, fix: String = "Save it again as .xlsx or CSV and upload that.", cause: Throwable? = null): KaitConfigurationException =
    KaitConfigurationException(UNREADABLE, "The uploaded file cannot be read: $problem. $fix", cause)

/** Gives a failure that the file's content causes the module's own words; any other one, such as the disk's, goes on. */
internal inline fun <T> damageAsRefusal(block: () -> T): T = try {
    block()
} catch (e: XMLStreamException) {
    throw unreadable("a part of the workbook is damaged", cause = e)
} catch (e: ZipException) {
    throw unreadable("the workbook is damaged", cause = e)
} catch (e: EOFException) {
    throw unreadable("the workbook is damaged", cause = e)
} catch (e: CharacterCodingException) {
    throw unreadable("its text is not UTF-8", "Save it as \"CSV UTF-8\" or .xlsx and upload that.", e)
}
