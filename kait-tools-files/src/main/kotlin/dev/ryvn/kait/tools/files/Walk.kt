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
 * slash. Two stars before a slash also stand for no folder at all.
 */
internal class Glob(private val glob: String, private val start: Path) {
    private val nameAlone = '/' !in glob
    private val matcher = run {
        if (glob.length > MAX_PATTERN) throw RefusedCall("the glob has ${glob.length} characters, and $MAX_PATTERN is the most. Give a shorter one.")
        try {
            start.fileSystem.getPathMatcher("glob:" + glob.replace("**/", "{,**/}"))
        } catch (_: PatternSyntaxException) {
            try {
                start.fileSystem.getPathMatcher("glob:$glob")
            } catch (e: PatternSyntaxException) {
                throw RefusedCall("the glob ${quoted(glob)} is not valid: ${e.description}. Write one such as \"*.md\" or \"reports/**/*.md\".", e)
            }
        }
    }

    fun fits(path: Path): Boolean = matcher.matches(if (nameAlone) path.fileName else start.relativize(path))
}

internal const val MAX_PATTERN = 256
