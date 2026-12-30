package dev.ryvn.kait.tools.files

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

/** What a write is to do now that the file has been looked at, with the answer for the model. */
internal sealed interface Plan {
    val answer: String

    /** Nothing: the file is as the write would leave it. */
    class Leave(override val answer: String) : Plan

    /** Put [bytes] in the place of the text with the hash [before], or of no file when that is null. */
    class Replace(val before: String?, val bytes: ByteArray, override val answer: String) : Plan
}

/** The file of [names] in [folder] as one write tool call changes it, one call at a time for each file in this process. */
internal class WriteTarget(private val folder: Folder, private val names: List<String>) {
    private val name = quoted(names)

    /**
     * Carries out what [plan] makes of the file. The new text goes to a file of its own beside it, which then takes its
     * place in one move: so the file has its old text or its new one, wherever the process stops. A [RefusedCall] or an
     * [IOException] is thrown only while nothing has changed; what the move itself throws is a [MoveFailed].
     */
    suspend fun write(wait: Duration, plan: (Path) -> Plan): String = alone(wait) {
        withContext(Dispatchers.IO) {
            val path = folder.forWriting(names)
            plan(path).also { if (it is Plan.Replace) replace(path, it) }.answer
        }
    }

    private suspend fun alone(wait: Duration, block: suspend () -> String): String {
        val file = folder.spelledAnyWay(names)
        val mutex = writers.join(file)
        var held = false
        try {
            // On a real clock, as a test's virtual time would end the wait at once.
            withContext(Dispatchers.Default) {
                withTimeoutOrNull(wait) {
                    mutex.lock()
                    held = true
                }
            }
            // It names no file of the other write, which may be to a name that only some file systems take for this one.
            if (!held) throw RefusedCall("the write to $name waited $wait for another one, which was still going on. Try again later.")
            return block()
        } finally {
            if (held) mutex.unlock()
            writers.leave(file)
        }
    }

    private fun replace(path: Path, next: Plan.Replace) {
        val permissions = if (next.before == null) null else permissionsOf(path)
        if (next.before != null && !Files.isWritable(path)) {
            throw RefusedCall("the file system does not let these tools write $name. Tell the user that the file is read-only.")
        }
        val made = mutableListOf<Path>()
        try {
            makeFolders(path.parent, made)
            made.add(draftOf(path))
            writeDraft(made.last(), next.bytes, permissions)
            if (folder.forWriting(names) != path || hashAt(path) != next.before) {
                throw RefusedCall("something else changed $name during this call. Read it again, then decide.")
            }
            move(made.last(), path)
        } catch (e: Exception) {
            // In the reverse order, as a folder has to be empty; one that has the file in it after all stays.
            made.asReversed().forEach(::deleteQuietly)
            throw e
        }
    }

    private fun move(draft: Path, path: Path) {
        try {
            Files.move(draft, path, ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            throw RefusedCall("the file system cannot replace a file in one step, and these tools write in no other way. Tell the user.", e)
        } catch (e: IOException) {
            throw MoveFailed(e)
        }
    }

    /** Makes [folder] and what is missing above it, the topmost first, and adds to [made] what it made. */
    private fun makeFolders(folder: Path, made: MutableList<Path>) {
        val missing = generateSequence(folder) { it.parent }.takeWhile { attributesOf(it) == null }.toList()
        for (path in missing.asReversed()) made.add(Files.createDirectory(path))
    }

    /** A new name beside [path], which no other call takes. */
    private fun draftOf(path: Path): Path {
        val prefix = ".kait-${sha256(path.fileName.toString().toByteArray()).take(NAME_DIGITS)}-"
        deleteOldDrafts(path.parent, prefix)
        return path.resolveSibling(prefix + hex(ByteArray(NAME_DIGITS / 2).also(random::nextBytes)) + ".tmp")
    }

    private fun writeDraft(draft: Path, bytes: ByteArray, permissions: Set<PosixFilePermission>?) {
        val privately = if (permissions == null) emptyArray() else arrayOf(PosixFilePermissions.asFileAttribute(OWNER_ONLY))
        Files.newByteChannel(draft, setOf(CREATE_NEW, WRITE), *privately).use { channel ->
            val rest = ByteBuffer.wrap(bytes)
            while (rest.hasRemaining()) channel.write(rest)
            (channel as? FileChannel)?.force(true)
        }
        if (permissions != null) Files.setPosixFilePermissions(draft, permissions)
    }

    /** Deletes what a process that stopped during a write to the same file left behind. */
    private fun deleteOldDrafts(folder: Path, prefix: String) {
        val old = System.currentTimeMillis() - OLD_DRAFT_MILLIS
        try {
            Files.newDirectoryStream(folder, "$prefix*.tmp").use { drafts ->
                drafts.filter { (attributesOf(it)?.lastModifiedTime()?.toMillis() ?: Long.MAX_VALUE) < old }.forEach(::deleteQuietly)
            }
        } catch (_: IOException) {
            // They only take room, so a write does not fail for them.
        } catch (_: DirectoryIteratorException) {
        }
    }

    private companion object {
        private val writers = FileLocks()
        private val random = SecureRandom()
        private const val NAME_DIGITS = 16
        private const val OLD_DRAFT_MILLIS = 3_600_000L
        private val OWNER_ONLY = PosixFilePermissions.fromString("rw-------")
    }
}

/** One lock for each file that calls write or wait to write, by [Folder.spelledAnyWay]; it is gone with the last of these calls. */
internal class FileLocks {
    private class Lock {
        val mutex = Mutex()
        var calls = 0
    }

    private val locks = ConcurrentHashMap<String, Lock>()

    val size: Int get() = locks.size

    /** The lock of [file], which stays the same one until every call that joined has [left][leave]. */
    fun join(file: String): Mutex = checkNotNull(locks.compute(file) { _, lock -> (lock ?: Lock()).also { it.calls++ } }).mutex

    fun leave(file: String) {
        locks.computeIfPresent(file) { _, lock -> lock.takeIf { --it.calls > 0 } }
    }
}

/** The move of the new file into its place failed, so the file may have either text; Kait leaves the outcome unknown. */
internal class MoveFailed(cause: IOException) : RuntimeException("The file system did not say whether the file was replaced.", cause)

private fun permissionsOf(path: Path): Set<PosixFilePermission>? =
    Files.getFileAttributeView(path, PosixFileAttributeView::class.java, NOFOLLOW_LINKS)?.readAttributes()?.permissions()

private fun deleteQuietly(path: Path) {
    try {
        Files.deleteIfExists(path)
    } catch (_: IOException) {
        // A folder that something else has used since stays.
    }
}

/** The SHA-256 of the file at [path], however large it is; null when there is none. */
internal fun hashAt(path: Path): String? {
    if (attributesOf(path) == null) return null
    val digest = MessageDigest.getInstance("SHA-256")
    opened(path, READ).use { channel ->
        val piece = ByteBuffer.allocate(CHUNK)
        while (channel.read(piece.clear()) >= 0) digest.update(piece.flip())
    }
    return hex(digest.digest())
}
