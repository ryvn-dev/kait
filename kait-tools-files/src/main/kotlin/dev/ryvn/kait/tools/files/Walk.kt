package dev.ryvn.kait.tools.files

import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.regex.PatternSyntaxException

/** One thing a walk met: its [attributes] are its own, never those of what a link leads to; null when it does not show them. */
internal class Met(val path: Path, val attributes: BasicFileAttributes?) {
    val kind: String = when {
        attributes == null -> "unreadable"
        attributes.isSymbolicLink -> "link"
        attributes.isDirectory -> "folder"
        attributes.isRegularFile -> "file"
        else -> "other"
    }

    /** Whether a folder that the walk does not go through may be behind it. */
    val mayBeFolder: Boolean get() = kind == "link" || kind == "unreadable"

    /** The size of a file; null for anything else. */
    val bytes: Long? = attributes?.takeIf { it.isRegularFile }?.size()
}

/**
 * Goes through a folder in the order of names, each folder before what is in it, until it met [most] entries. It goes
 * through no link that it meets.
 */
internal class Walk(private val most: Int = MAX_MET, private val step: () -> Unit) {
    private var met = 0
    private var unreadable = 0
    private var stopped = false

    /** Calls [visit] for all that is up to [depth] levels below [folder], until it returns false. */
    fun through(folder: Path, depth: Int, visit: (Met) -> Boolean): Boolean {
        val paths = try {
            entriesOf(folder)
        } catch (_: IOException) {
            unreadable++
            return true
        }
        for (path in paths) {
            step()
            val attributes = try {
                attributesOf(path) ?: continue
            } catch (_: IOException) {
                null
            }
            if (!visit(Met(path, attributes))) return false
            if (depth > 1 && attributes?.isDirectory == true && !through(path, depth - 1, visit)) return false
        }
        return true
    }

    private fun entriesOf(folder: Path): List<Path> = try {
        Files.newDirectoryStream(folder).use { stream ->
            val paths = mutableListOf<Path>()
            for (path in stream) {
                step()
                if (met == most) {
                    stopped = true
                    break
                }
                met++
                paths.add(path)
            }
            paths.sortedBy { it.fileName.toString() }
        }
    } catch (e: DirectoryIteratorException) {
        throw e.cause ?: e
    }

    /** What the walk left out, as sentences for the model; empty when nothing. */
    fun leftOut(): String = buildString {
        if (unreadable > 0) append(" ${counted(unreadable, "folder")} could not be read.")
        if (stopped) append(" Only $most entries were looked at, so some are left out: name a smaller part of the folder with path.")
    }
}

private const val MAX_MET = 100_000

internal fun counted(count: Int, noun: String): String = "$count $noun${if (count == 1) "" else "s"}"

/**
 * Whether what is at a path fits [glob], which is about the path from [start] on, or about the name alone when it has no
 * slash. Two stars that are a name of their own before a slash stand for any number of folders, none included.
 */
internal class Glob(private val glob: String, private val start: Path) {
    private val nameAlone = '/' !in glob
    private val matchers = run {
        if (glob.length > MAX_PATTERN) throw RefusedCall("the glob has ${glob.length} characters, and $MAX_PATTERN is the most. Give a shorter one.")
        try {
            // Java takes no braces inside braces, so it gets each choice without them.
            val choices = Braces(glob).writtenOut()
            val matchers = choices.map { start.fileSystem.getPathMatcher("glob:" + it.replace(ANY_FOLDERS, "{,**/}")) }
            val never = choices.firstOrNull { choice -> choice.split('/').any { it in NO_NAMES } }
            if (never != null) {
                throw RefusedCall(
                    "the glob asks for ${quoted(never)}, which fits no path here: a path has no slash at its start or end, and no empty name, " +
                        "\".\" or \"..\" in it. $SUCH_A_GLOB",
                )
            }
            matchers
        } catch (e: PatternSyntaxException) {
            throw RefusedCall("the glob ${quoted(glob)} is not valid: ${e.description}. $SUCH_A_GLOB", e)
        }
    }

    fun fits(path: Path): Boolean {
        val asked = if (nameAlone) path.fileName else start.relativize(path)
        return matchers.any { it.matches(asked) }
    }

    private companion object {
        private val ANY_FOLDERS = Regex("(?<![^/])\\*\\*/")
        private val NO_NAMES = setOf("", ".", "..")
        private const val SUCH_A_GLOB = "Write one such as \"*.md\" or \"reports/**/*.md\"."
    }
}

/** Writes out the braces of [glob] as a shell does, before anything else in it is read: `a{b,c/{d,e}}` is `ab`, `ac/d` and `ac/e`. */
private class Braces(private val glob: String) {
    private var at = 0

    fun writtenOut(): List<String> = untilEnd(inside = false)

    /** What is from here to the end, or [inside] braces to the comma or the brace that ends one of their choices. */
    private fun untilEnd(inside: Boolean): List<String> {
        var written = listOf("")
        while (at < glob.length && !(inside && glob[at] in ",}")) {
            val next = if (glob[at] == '{') choices() else listOf(asItIs())
            if (written.size * next.size > MAX_GLOBS) {
                throw RefusedCall("the glob ${quoted(glob)} stands for more than $MAX_GLOBS globs, one for each choice in its braces. Give one with fewer braces.")
            }
            written = written.flatMap { before -> next.map { before + it } }
        }
        return written
    }

    private fun choices(): List<String> {
        val opened = at
        val choices = mutableListOf<String>()
        do {
            at++
            choices += untilEnd(inside = true)
            if (at == glob.length) throw PatternSyntaxException("Missing '}'", glob, opened)
        } while (glob[at] == ',')
        at++
        return choices
    }

    /** The next character with the one that it escapes, or the whole set that it opens. */
    private fun asItIs(): String {
        val from = at
        at = when (glob[at]) {
            '\\' -> at + 2
            '[' -> glob.indexOf(']', at) + 1
            else -> at + 1
        }.let { if (it in 1..glob.length) it else glob.length }
        return glob.substring(from, at)
    }

    private companion object {
        private const val MAX_GLOBS = 1_000
    }
}

internal const val MAX_PATTERN = 256
