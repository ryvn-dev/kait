package dev.ryvn.kait.tools.files

import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException
import kotlin.time.Duration

internal class Limits(
    val maxLines: Int,
    val maxCharacters: Int,
    val maxLineCharacters: Int,
    val maxEntries: Int,
    val maxReadBytes: Long,
    val maxWriteBytes: Long,
    val timeout: Duration,
)

/** The three reads of one call in [folder]; [stop] ends them between two steps. An answer that names the search tool gets its name. */
internal class Reads(private val folder: Folder, private val limits: Limits, private val stop: Stop) {
    private val longestLine = minOf(limits.maxLineCharacters, limits.maxCharacters)

    fun list(names: List<String>, glob: String?, depth: Int, from: Long): String {
        val start = folder.existing(names)
        if (!Files.isDirectory(start)) {
            if (!Files.isRegularFile(start)) throw RefusedCall("${quoted(names)} is neither a folder nor a regular file. Give another path.")
            throw RefusedCall("${quoted(names)} is a file, not a folder. Read it, or list the folder it is in.")
        }
        val fits = glob?.let { Glob(it, start) }
        val page = Page(from, limits.maxEntries, limits.maxCharacters)
        val walk = Walk(step = stop::check)
        val left = LeftOut(limits.maxReadBytes)
        var mayHide = false
        walk.through(start, depth) { met ->
            if (fits?.fits(met.path) == false) {
                // What is in an entry of the last level was not asked for.
                if (met.mayBeFolder && start.relativize(met.path).nameCount < depth) mayHide = true
                left.pass(met.kind, asked = false)
            } else {
                page.add { row(folder.nameOf(met.path), met.kind, met.bytes) }
            }
        }
        val unlisted = left.reasons()?.let { " Not listed: $it." }.orEmpty()
        val unwalked = walk.leftOut()
        return page.status("entry", "entries", "fromEntry", unlisted + unwalked, mayHide || unwalked.isNotEmpty()) + page.lines()
    }

    fun read(names: List<String>, from: Long, searchTool: String): String {
        val path = folder.existing(names)
        val text = textAt(path, quoted(names))
        val page = Page(from, limits.maxLines, limits.maxCharacters)
        var number = 0L
        for (line in linesOf(text)) {
            stop.check()
            number++
            if (!page.add(cut = line.length > longestLine) { "$number\t${cutLine(line, longestLine)}" }) break
        }
        val note = lineEnds(text)?.let { " $it." }.orEmpty()
        return page.status("line", "lines", "fromLine", page.cutLines(searchTool)) + note + page.lines()
    }

    /** The text of the file at [path], which the model knows by [name]. */
    private fun textAt(path: Path, name: String): String {
        val found = attributesOf(path)
        if (found?.isDirectory == true) throw RefusedCall("$name is a folder. List it to see the files in it.")
        if (found?.isRegularFile != true) throw RefusedCall("$name is no regular file. Give another path.")
        val bytes = try {
            bytesOf(path, limits.maxReadBytes, stop::check)
        } catch (e: AccessDeniedException) {
            throw notReadable(name, e)
        } ?: throw RefusedCall("$name has more than ${limits.maxReadBytes} bytes, the most that these tools read.")
        return textOf(bytes) ?: throw RefusedCall("$name is not UTF-8 text (${counted(bytes.size, "byte")}). These tools read text only.")
    }

    fun search(names: List<String>, pattern: String, glob: String?, ignoreCase: Boolean, from: Long, searchTool: String): String {
        val wanted = patternOf(pattern, ignoreCase)
        val start = folder.existing(names)
        val page = Page(from, limits.maxEntries, limits.maxCharacters)
        val walk = Walk(step = stop::check)
        val left = LeftOut(limits.maxReadBytes)
        var unused = ""
        if (Files.isDirectory(start)) {
            val fits = glob?.let { Glob(it, start) }
            walk.through(start, Int.MAX_VALUE) { met ->
                val asked = fits?.fits(met.path) != false
                if (met.kind == "file" && asked) searchFile(met.path, wanted, page, left) else left.pass(met.kind, asked)
            }
        } else {
            searchFile(start, wanted, page, left)
            if (glob != null) unused = " The glob was not used: it picks files of a folder, and path names no folder."
        }
        val unsearched = left.reasons()?.let { " Not searched: $it." }.orEmpty()
        return page.status("matching line", "matching lines", "fromMatch", unsearched + walk.leftOut() + page.cutLines(searchTool)) + unused + page.lines()
    }

    /** Adds the lines of the file at [path] that [wanted] matches; false when the page is full. */
    private fun searchFile(path: Path, wanted: Pattern, page: Page, left: LeftOut): Boolean {
        val bytes = try {
            val found = attributesOf(path) ?: return true
            if (!found.isRegularFile) return left.pass(Met(path, found).kind, asked = true)
            bytesOf(path, limits.maxReadBytes, stop::check)
        } catch (_: NoSuchFileException) {
            return true
        } catch (_: IOException) {
            left.unreadable++
            return true
        }
        if (bytes == null) left.tooLarge++
        val text = bytes?.let(::textOf)
        if (bytes != null && text == null) left.notText++
        val matcher = wanted.matcher("")
        val name = folder.nameOf(path)
        for ((index, line) in linesOf(text ?: return true).withIndex()) {
            stop.check()
            val found = try {
                matcher.reset(Watched(line, stop)).find()
            } catch (e: StackOverflowError) {
                throw RefusedCall("the pattern is too deep for a long line of ${quoted(name)}. Write it without repeated groups, such as [ab]* in place of (a|b)*.", e)
            }
            if (found && !page.add(cut = line.length > longestLine) { row(name, index + 1, cutLine(line, longestLine, near = matcher.start())) }) return false
        }
        return true
    }
}

/** What a call met and left out, each for its reason. */
internal class LeftOut(private val maxReadBytes: Long) {
    var notText = 0
    var tooLarge = 0
    var unreadable = 0
    private var links = 0
    private var unknown = 0
    private var other = 0

    /**
     * Counts what is of [kind] when it is no file and no folder, and returns true to go on. A link, or an entry that does not
     * show what it is, may stand for a folder with files that the glob fits, so it counts also when it was not [asked] for.
     */
    fun pass(kind: String, asked: Boolean): Boolean {
        when (kind) {
            "link" -> links++
            "unreadable" -> unknown++
            "other" -> if (asked) other++
        }
        return true
    }

    /** The reasons with their counts, for the model; null when nothing was left out. */
    fun reasons(): String? = listOfNotNull(
        if (notText > 0) "${counted(notText, "file")} not in UTF-8 text" else null,
        if (tooLarge > 0) "${counted(tooLarge, "file")} of more than $maxReadBytes bytes" else null,
        if (unreadable > 0) "${counted(unreadable, "file")} that could not be read" else null,
        if (links > 0) counted(links, "link") else null,
        if (unknown > 0) "${if (unknown == 1) "1 entry" else "$unknown entries"} that could not be read" else null,
        if (other > 0) if (other == 1) "1 entry that is no regular file" else "$other entries that are no regular files" else null,
    ).ifEmpty { null }?.joinToString()
}

private fun patternOf(pattern: String, ignoreCase: Boolean): Pattern {
    if (pattern.isEmpty()) throw RefusedCall("the pattern is empty. Give the text to look for, as a regular expression.")
    if (pattern.length > MAX_PATTERN) {
        throw RefusedCall("the pattern has ${pattern.length} characters, and $MAX_PATTERN is the most. Give a shorter one.")
    }
    return try {
        Pattern.compile(pattern, if (ignoreCase) Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE else 0)
    } catch (e: PatternSyntaxException) {
        throw RefusedCall("the pattern is not a valid regular expression: ${e.description}. Write a \\ before a character that is meant as itself, such as \\( or \\[.", e)
    }
}

/** [text] for a matcher, which reads it character by character: so a match that goes on and on is stopped here. */
private class Watched(private val text: String, private val stop: Stop) : CharSequence {
    private var reads = 0

    override val length: Int get() = text.length

    override fun get(index: Int): Char {
        if (++reads and READS_BETWEEN_CHECKS == 0) stop.check()
        return text[index]
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = text.subSequence(startIndex, endIndex)

    override fun toString(): String = text
}

private const val READS_BETWEEN_CHECKS = 1_023
