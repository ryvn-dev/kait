package dev.ryvn.kait.tools.code

import dev.ryvn.kait.KaitConfigurationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.time.Clock
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/** `result.json`: how a run ended, what it printed and the files it left. */
@Serializable
internal class StoredRun(
    val exitCode: Int?,
    val timedOut: Boolean,
    val outOfMemory: Boolean,
    val stdout: String,
    val stderr: String,
    val leftOut: Int,
    val files: List<StoredFile>,
    /** Whether the program left no space in its work directory; what it printed and the files left out held these bytes. */
    val full: Boolean = false,
    val printedBytes: Long = 0,
    val leftOutBytes: Long = 0,
)

/** One file of a [StoredRun]; [stored] is its name below `files/`. */
@Serializable
internal class StoredFile(val name: String, val stored: String, val mediaType: String, val size: Long, val sha256: String)

private const val RESULT = "result.json"
private const val FILES = "files"
private val KEY = Regex("[0-9a-f]{64}")
private val UNFINISHED = Regex("\\.run-(\\d{1,18})-.*")
private val OTHERS_WRITE = setOf(PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE)
private val random = SecureRandom()

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

internal fun randomHex(bytes: Int): String = ByteArray(bytes).also(random::nextBytes).hex()

/**
 * Finished runs under `<key>/`, and runs under way under `.run-<deadline>-<random>/`, which becomes the former by one
 * rename. The age of a result is the modification time of its `result.json`, set from [clock].
 */
internal class ResultStore private constructor(private val directory: Path, private val keep: Duration, private val clock: Clock) {
    fun begin(deadline: Long): Path = Files.createDirectory(directory.resolve(".run-$deadline-${randomHex(8)}"))

    fun filesOf(unfinished: Path): Path = Files.createDirectories(unfinished.resolve(FILES))

    fun find(key: String): StoredRun? {
        val result = directory.resolve(key).resolve(RESULT)
        return try {
            if (isOld(result)) null else Json.decodeFromString<StoredRun>(Files.readString(result))
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        }
    }

    /** Puts [run] in place under [key]. When another process was first, its result stays and is returned. */
    fun put(key: String, unfinished: Path, run: StoredRun): StoredRun {
        val result = unfinished.resolve(RESULT)
        Files.writeString(result, Json.encodeToString(StoredRun.serializer(), run))
        Files.setLastModifiedTime(result, FileTime.from(clock.instant()))
        val place = directory.resolve(key)
        repeat(2) {
            try {
                move(unfinished, place)
                return run
            } catch (e: IOException) {
                if (!Files.exists(place)) throw e
                find(key)?.let { return it }
                delete(place)
            }
        }
        throw IOException("A result could not be put in place.")
    }

    fun path(key: String, file: StoredFile): Path = directory.resolve(key).resolve(FILES).resolve(file.stored)

    fun file(id: String): Path? {
        val key = id.substringBefore('/')
        if (!KEY.matches(key)) return null
        val file = find(key)?.files?.firstOrNull { "$key/${it.name}" == id } ?: return null
        return path(key, file).takeIf(Files::isRegularFile)
    }

    /** Removes results that are too old and what runs past their deadline left behind. */
    fun sweep() {
        val now = clock.instant().epochSecond
        val old = try {
            Files.list(directory).use { entries ->
                entries.toList().filter { entry ->
                    val name = entry.fileName.toString()
                    val deadline = UNFINISHED.matchEntire(name)?.groupValues?.get(1)?.toLong()
                    if (deadline != null) deadline < now else KEY.matches(name) && isOld(entry.resolve(RESULT))
                }
            }
        } catch (_: IOException) {
            return
        }
        old.forEach(::delete)
    }

    /** Removes [directory] and what is in it, as far as that is possible; the next sweep tries again. */
    fun delete(directory: Path) {
        try {
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        } catch (_: IOException) {
        } catch (_: UncheckedIOException) {
        }
    }

    private fun isOld(result: Path): Boolean = try {
        Files.getLastModifiedTime(result).toInstant() + keep.toJavaDuration() < clock.instant()
    } catch (_: NoSuchFileException) {
        true
    }

    companion object {
        /** Throws KAIT-E244 when [directory] cannot be made, cannot be written, or can be changed by another user. */
        fun open(directory: Path, keep: Duration, clock: Clock): ResultStore {
            val real = try {
                val posix = "posix" in directory.fileSystem.supportedFileAttributeViews()
                if (!Files.isDirectory(directory)) {
                    val attributes = if (posix) arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))) else emptyArray()
                    Files.createDirectories(directory, *attributes)
                }
                val trial = Files.createTempFile(directory, ".trial-", "")
                val user = if (posix) Files.getOwner(trial) else null
                Files.delete(trial)
                if (posix) {
                    if (Files.getOwner(directory) != user) throw unusable("belongs to another user, who could plant a result in it")
                    if (Files.getPosixFilePermissions(directory).any { it in OTHERS_WRITE }) {
                        throw unusable("can be written by other users, who could plant a result in it")
                    }
                }
                directory.toRealPath()
            } catch (e: IOException) {
                throw unusable("cannot be created or written", e)
            }
            return ResultStore(real, keep, clock)
        }

        private fun unusable(problem: String, cause: IOException? = null) = KaitConfigurationException(
            "KAIT-E244",
            "CodeSandbox.docker: the results directory $problem, so no sandbox was started. Pass results a directory that only " +
                "the user of this process can write.",
            cause,
        )

        private fun move(from: Path, to: Path) {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(from, to)
            }
        }
    }
}
