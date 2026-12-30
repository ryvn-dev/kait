package dev.ryvn.kait.test

import dev.ryvn.kait.KaitConfigurationException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/** The environment variable that build services set; where it is set, a test compares kept files and writes none. */
internal const val CI_VARIABLE: String = "CI"

internal const val VERIFY_WRITES: String = "verifyWrites"
internal const val VERIFY_EFFECTS: String = "verifyEffects"
internal const val SEARCH_MOVES: String = "searchMoves"

private const val PROMISES_FILE = "promises.txt"
private const val HISTORIES_FOLDER = "histories"
private const val HISTORY_FILE = ".txt"

/** Whether [value] of [CI_VARIABLE] says that this is no developer's machine: it is set, and to something else than no. */
internal fun isCi(value: String?): Boolean = value?.trim()?.lowercase() !in setOf(null, "", "false", "0")

/** What decides whether kept files are written: the machine, the [reason] to accept a change, and who used a folder before. */
internal class Keeping(val ci: Boolean, val reason: String?, val folders: UsedFolders = UsedFolders(), val today: () -> LocalDate = LocalDate::now) {
    companion object {
        private val inThisProcess = UsedFolders()

        /** What the environment of this process says. */
        fun here(): Keeping = Keeping(isCi(System.getenv(CI_VARIABLE)), System.getenv(ACCEPT_VARIABLE)?.ifBlank { null }, inThisProcess)
    }
}

/**
 * The folders that the tests of one process keep files in. The code does not change while a process runs, so two searches
 * that differ and name one folder are two tests, and each would find the files of the other wrong.
 */
internal class UsedFolders {
    private val users = ConcurrentHashMap<Path, String>()
    private val promises = ConcurrentHashMap<Path, Promises>()

    /** Notes that [user] keeps files in [dir]; refuses a second one. */
    fun use(dir: Path, user: String) {
        val first = users.putIfAbsent(dir.toAbsolutePath().normalize(), user) ?: return
        if (first != user) throw twoTests(dir, "one is $first, the other is $user")
    }

    /** Notes what a user of [dir] promises, without its histories; refuses a second one that promises something else. */
    fun promise(dir: Path, now: Promises) {
        val first = promises.putIfAbsent(dir.toAbsolutePath().normalize(), now) ?: return
        val differs = promiseChanges(first, now).firstOrNull() ?: return
        throw twoTests(dir, "in this run they do not promise the same, such as: $differs")
    }
}

private fun twoTests(dir: Path, how: String) = KaitConfigurationException(
    KEPT_CODE,
    "The folder $dir keeps the files of two tests: $how. Nothing was compared and nothing was written. Pass a folder of its own to " +
        "each, such as keep(Path.of(\"$dir-2\")) in the second.",
)

/** A history that broke a rule, in a [file] of its own; [replay] is what plays it, as `replay` of a search takes it. */
internal class KeptHistory(val file: Path, val replay: String) {
    val name: String get() = file.fileName.toString().removeSuffix(HISTORY_FILE)
}

/** Where a history went that broke a rule: the [file] that has it, or null, and what the report [says] about that. */
internal class WhereKept(val file: Path?, val says: String)

/**
 * The folder [dir] of the test that calls [search], with the histories it found and the promises of its application. It
 * knows histories and promises as text and asks nothing of a store, so a search without one can keep files too.
 */
internal class KeptFolder(val dir: Path, val search: String, val keeping: Keeping) {
    val promises: Path = dir.resolve(PROMISES_FILE)
    val historiesDir: Path = dir.resolve(HISTORIES_FOLDER)

    /** The file of the kept history [name]. */
    fun fileOf(name: String): Path = historiesDir.resolve(name + HISTORY_FILE)

    /** Notes that [test] keeps its files here, and refuses it when another one in this process does. */
    fun usedBy(test: String) = keeping.folders.use(dir, test)

    /** Every kept history, by the names of the files. */
    fun histories(): List<KeptHistory> {
        if (!Files.isDirectory(historiesDir)) return emptyList()
        val files = Files.list(historiesDir).use { found -> found.filter { it.fileName.toString().endsWith(HISTORY_FILE) }.toList() }
        return files.sortedBy { it.fileName.toString() }.map(::read)
    }

    /** The first line that is no comment has the search and what plays the history; what follows is for a reader. */
    private fun read(file: Path): KeptHistory {
        val text = try {
            Files.readString(file)
        } catch (failure: IOException) {
            throw notPlayed(file, "it is no text file this process can read ($failure)", failure)
        }
        val line = text.removePrefix("\uFEFF").lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: throw notPlayed(file, "it has no line but comments")
        val (kind, replay) = line.split(Regex("\\s+"), limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        if (kind != search || replay.isEmpty()) {
            throw notPlayed(file, "its first line that is no comment is \"${line.take(120)}\", and this test plays lines that begin with \"$search\"")
        }
        return KeptHistory(file, replay)
    }

    /** The error for a [file] that this test cannot play. */
    fun notPlayed(file: Path, why: String, cause: Throwable? = null) = KaitConfigurationException(
        KEPT_CODE,
        "The kept history $file was not played: $why. Restore the file from git. If another test keeps its files in $dir, pass a folder " +
            "of its own to each.",
        cause,
    )

    /**
     * Keeps the history that [replay] plays, which broke [rule], unless a file has it already or this is no developer's
     * machine. [steps] are the lines of the report about it. The name of the file comes from its content: two branches
     * that keep something else have two files, and two that keep the same have the same file.
     */
    fun keep(rule: String, replay: String, steps: List<String>): WhereKept {
        histories().firstOrNull { it.replay == replay }?.let { return WhereKept(it.file, "It is kept as ${it.file}.") }
        val line = "$search  $replay"
        if (keeping.ci) {
            return WhereKept(
                null,
                "It was not kept, because $CI_VARIABLE is set and nothing is written there. Run this test on your machine: it finds the history " +
                    "again and keeps it in $historiesDir. Or commit a file $historiesDir/<any name>$HISTORY_FILE with this line:  $line",
            )
        }
        val text = buildString {
            appendLine("# A history that broke a rule, kept by $search. Commit this file: the test plays it first in every run, before it searches.")
            appendLine("# Broken rule: ${rule.trim().replace(Regex("\\s+"), " ")}")
            appendLine(line)
            appendLine()
            steps.forEach { appendLine(it.trimEnd()) }
        }
        return try {
            val file = fileFor(text)
            writeWhole(file, text)
            WhereKept(file, "Commit $file: from now on this test plays it first, before it searches, and passes once the application is repaired.")
        } catch (failure: IOException) {
            WhereKept(null, "It could not be kept in $historiesDir: $failure. Pass a folder this process can write.")
        }
    }

    /** The file whose name is the first characters of the hash of [text], as many as it takes to be no other text's. */
    private fun fileFor(text: String): Path {
        val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        return (NAME_LENGTH..hash.length).asSequence().map { historiesDir.resolve(hash.take(it) + HISTORY_FILE) }
            .first { !Files.exists(it) || Files.readString(it) == text }
    }

    private companion object {
        const val NAME_LENGTH = 8
    }
}
