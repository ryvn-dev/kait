package dev.ryvn.kait.test

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * What a search throws when it found a counterexample. A build that prints only the class of a failure still says with this
 * name what happened. A search that could not be made throws a plain [AssertionError].
 */
internal class RuleBrokenByCounterexampleError(message: String, cause: Throwable? = null) : AssertionError(message, cause)

/**
 * The file in the build folder of [test] that has the last counterexample of that test, for a reader whose build prints no
 * message. Like the files of [Keeping] it is not written where [ci] is true.
 */
internal class CounterexampleFile(private val test: ThisTest, private val ci: Boolean) {
    private fun path(): Path? = if (ci) null else test.buildFolder()?.resolve(FOLDER)?.resolve("${test.fileName}.txt")

    /** Deletes what an earlier run left, since this one says anew whether a rule is broken. What this process wrote stays. */
    fun forgetEarlierRun() {
        try {
            path()?.takeIf { it !in written }?.let { Files.deleteIfExists(it) }
        } catch (_: Exception) {
            // The search says what it finds whatever becomes of an old file.
        }
    }

    /** Writes [report], which begins with the broken [rule] in the file, and returns what the test throws. */
    fun error(rule: String, report: String, cause: Throwable? = null): RuleBrokenByCounterexampleError {
        val unwritten = try {
            path()?.let {
                writeWhole(it, "Broken rule: ${rule.trim().replace(Regex("\\s+"), " ")}\n\n${report.trimEnd()}\n")
                written.add(it)
            }
            null
        } catch (failure: Exception) {
            "This report could not be written to a file in the build folder: $failure."
        }
        return RuleBrokenByCounterexampleError(if (unwritten == null) report else "${report.trimEnd()}\n$unwritten", cause)
    }

    private companion object {
        const val FOLDER = "kait/counterexamples"

        /** The files of this process: a test that searches twice does not lose what the first search found. */
        val written: MutableSet<Path> = ConcurrentHashMap.newKeySet()
    }
}
