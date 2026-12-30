package dev.ryvn.kait.tools.files

import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.text.Normalizer
import java.util.Locale

/** A call that cannot be answered as it was made; [message] is written for the model and holds no path of the host. */
internal class RefusedCall(message: String, cause: Throwable? = null) : Exception(message, cause)

private const val MAX_PATH_CHARACTERS = 4_096
private const val MAX_PATH_NAMES = 255

/** The names in the path [given] by a model, from the top of the folder down. It reads the text alone and asks no disk. */
internal fun namesIn(given: String): List<String> {
    if (given.length > MAX_PATH_CHARACTERS) {
        throw RefusedCall("the path has ${given.length} characters, and $MAX_PATH_CHARACTERS is the most. Give a shorter one.")
    }
    if ('\u0000' in given) throw RefusedCall("the path has a NUL character. Leave it out.")
    whole("the path", given)
    if (given.startsWith("/")) {
        throw RefusedCall("${quoted(given)} is an absolute path. Give one from the top of the folder, such as \"reports/q3.md\".")
    }
    val names = given.split('/').filter { it.isNotEmpty() && it != "." }
    if (".." in names) {
        throw RefusedCall("${quoted(given)} has \"..\" in it. Give the path from the top of the folder without it, such as \"reports/q3.md\".")
    }
    if (names.size > MAX_PATH_NAMES) {
        throw RefusedCall("the path has ${names.size} names, and $MAX_PATH_NAMES is the most. Give a shorter one.")
    }
    return names
}

/** [namesIn] of a path that has to name a file. */
internal fun fileNamesIn(given: String): List<String> = namesIn(given).ifEmpty {
    throw RefusedCall("the path names no file. Give the path of one, such as \"reports/q3.md\".")
}

/** The folder of one call, found once: [real] is where it is after every link of the path the application gave. */
internal class Folder private constructor(private val real: Path) {
    /** Where the path of [names] really is, which is in this folder; refuses one that is not there or that a link leads out of it. */
    fun existing(names: List<String>): Path {
        val path = pathOf(names)
        val there = try {
            path.toRealPath()
        } catch (e: IOException) {
            throw notThere(names, e) ?: e
        }
        return if (there.startsWith(real)) there else throw notThere(names) ?: throughLink(names)
    }

    /** Where to write the file of [names]: no name on the way to it is a link, nor is the file. What is missing may be made. */
    fun forWriting(names: List<String>): Path {
        var at = real
        var deepest = real
        for ((index, name) in names.withIndex()) {
            at = at.child(name)
            val found = attributesOf(at) ?: continue
            val sofar = names.take(index + 1)
            if (found.isSymbolicLink) throw throughLink(names, sofar)
            if (index < names.lastIndex) {
                if (!found.isDirectory) throw RefusedCall("${quoted(sofar)} is a file, so there can be nothing in it. Give another path.")
            } else if (found.isDirectory) {
                throw RefusedCall("${quoted(sofar)} is a folder. Give the path of a file.")
            } else if (!found.isRegularFile) {
                throw RefusedCall("${quoted(sofar)} is no regular file. Give another path.")
            }
            deepest = at
        }
        val there = deepest.toRealPath()
        if (!there.startsWith(real)) throw throughLink(names)
        // The application's check saw the name as the model wrote it, so no other name of the file will do.
        if (there != deepest) {
            throw RefusedCall("the file system has ${quoted(nameOf(deepest))} under the name ${quoted(nameOf(there))}. Use that one.")
        }
        return at
    }

    /** One text for every spelling of [names] that some file system takes for the same file. */
    fun spelledAnyWay(names: List<String>): String =
        Normalizer.normalize("$real/${names.joinToString("/")}", Normalizer.Form.NFC).lowercase(Locale.ROOT)

    /** [path], which is in this folder, as a model names it. */
    fun nameOf(path: Path): String = real.relativize(path).joinToString("/")

    private fun pathOf(names: List<String>): Path = names.fold(real) { at, name -> at.child(name) }

    /** What to tell of names that lead nowhere or out of this folder; null when the failure is the disk's. */
    private fun notThere(names: List<String>, cause: IOException? = null): RefusedCall? {
        var at = real
        for ((index, name) in names.withIndex()) {
            at = at.child(name)
            val found = try {
                attributesOf(at)
            } catch (_: IOException) {
                break
            } ?: break
            if (found.isSymbolicLink && !staysHere(at)) return throughLink(names, names.take(index + 1), cause)
            if (index < names.lastIndex && !Files.isDirectory(at)) return nothingAt(names, cause)
        }
        return when (cause) {
            is NoSuchFileException -> nothingAt(names, cause)
            is AccessDeniedException -> notReadable(quoted(names), cause)
            else -> null
        }
    }

    private fun staysHere(link: Path): Boolean = try {
        link.toRealPath().startsWith(real)
    } catch (_: IOException) {
        false
    }

    private fun nothingAt(names: List<String>, cause: IOException?) =
        RefusedCall("there is nothing at ${quoted(names)}. List the folder to see what there is.", cause)

    /** Refuses [names] for the [link] on the way to them; null when something else changed it before it could be named. */
    private fun throughLink(names: List<String>, link: List<String>? = null, cause: IOException? = null): RefusedCall {
        val which = if (link == null) "a link" else "the link ${quoted(link)}"
        return RefusedCall("${quoted(names)} goes through $which, which this tool does not follow. Give a path without it.", cause)
    }

    companion object {
        fun open(given: Path): Folder {
            val real = try {
                given.toRealPath()
            } catch (e: IOException) {
                throw RefusedCall(NO_FOLDER, e)
            }
            return if (Files.isDirectory(real)) Folder(real) else throw RefusedCall(NO_FOLDER)
        }

        private const val NO_FOLDER = "the folder that these tools work in is not there or cannot be opened. No other path helps: " +
            "tell the user that the files cannot be reached."
    }
}

internal fun notReadable(name: String, cause: IOException) = RefusedCall(
    "the file system does not let these tools read $name. No other call changes that: tell the user that it cannot be read.",
    cause,
)

/** What is at [path] itself, a link not followed; null when nothing is there. */
internal fun attributesOf(path: Path): BasicFileAttributes? = try {
    Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
} catch (_: NoSuchFileException) {
    null
}

/** [name] in this folder, when this file system takes it as one name and no more. */
private fun Path.child(name: String): Path {
    val one = try {
        fileSystem.getPath(name)
    } catch (_: InvalidPathException) {
        null
    }
    if (one == null || one.root != null || one.nameCount != 1 || one.toString() != name) {
        throw RefusedCall("the file system does not take ${quoted(name)} as a name. Give another path.")
    }
    return resolve(one)
}
