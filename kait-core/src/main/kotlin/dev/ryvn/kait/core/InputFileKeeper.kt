@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.InputFile
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.MessageFiles
import dev.ryvn.kait.UserInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What a run starts with: the user's [text] and the [files] sent with it, already kept under the run. [counted] is what
 * the run's file limits count from the start.
 */
internal class RunInput(val text: String, val files: List<FileContentPart> = emptyList(), val counted: RunFiles = RunFiles())

/** A [UserInput] whose [files] were read and are within the agent's limits, before any of them is saved. */
internal class CheckedInput(val text: String, val files: List<CheckedFile>, val counted: RunFiles)

/** File [source] of a message as [part] names it, still without a run; [label] is what an error calls it. */
internal class CheckedFile(val source: InputFile, val part: FileContentPart, val label: String)

/**
 * Takes the files of a message for a run that has not started: [check] reads and hashes each and holds it to the agent's
 * [limits], [save] puts the bytes in the agent's file store. A file that is refused throws KAIT-E150, before the run.
 */
internal class InputFileKeeper(private val files: AgentFiles, private val limits: FileLimits) {
    suspend fun check(input: UserInput): CheckedInput {
        val counted = RunFiles()
        if (input.files.isEmpty()) return CheckedInput(input.text, emptyList(), counted)
        files.store()
        val checked = input.files.mapIndexed { index, file ->
            val name = plainName(file.name)
            val label = "File ${index + 1} of the message${name?.let { ", '$it'," }.orEmpty()}"
            val read = try {
                withContext(Dispatchers.IO) { file.open().use { Hashed.of(it, limits.maxFileBytes) { _, _ -> } } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw unreadable(label, e)
            } ?: throw refused(
                label, "it has more than ${limits.maxFileBytes} bytes, which is maxFileBytes",
                "Send a smaller file, or raise maxFileBytes in the agent's builder.",
            )
            val type = file.mediaType?.takeIf { it.isNotBlank() } ?: sniffed(read.head)
            if (limits.mediaTypes != null && type !in limits.mediaTypes) {
                throw refused(
                    label, "its media type is $type and fileMediaTypes allows only ${limits.mediaTypes.sorted().joinToString()}",
                    "Send a file of an allowed type, or add the type to fileMediaTypes in the agent's builder.",
                )
            }
            counted.admit(read.id, read.bytes, limits)?.let {
                throw refused(label, it, "Send fewer or smaller files, or raise the limit in the agent's builder.")
            }
            CheckedFile(file, FileContentPart(read.id, read.bytes, type, name), label)
        }
        return CheckedInput(input.text, checked, counted)
    }

    suspend fun save(runId: String, input: CheckedInput): RunInput =
        RunInput(input.text, input.files.map { save(runId, it) }, input.counted)

    private suspend fun save(runId: String, file: CheckedFile): FileContentPart {
        val part = FileContentPart(file.part.id, file.part.bytes, file.part.mediaType, file.part.name, runId)
        val again = SecondReading(file.source)
        try {
            files.store().save(runId, part, again::open)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            again.failure?.let { throw unreadable(file.label, it) }
            if (again.changedFrom(part)) throw changed(file.label, e)
            throw e
        }
        if (again.streams.any { it.hash != part.id }) {
            // A store that took other bytes than the part names, or not all of them, is not believed: its file goes again.
            withContext(NonCancellable) { files.store().delete(runId, setOf(part.id)) }
            throw changed(file.label, null)
        }
        return part
    }

    private fun unreadable(label: String, cause: Exception): KaitConfigurationException = refused(
        label, "it could not be read (${cause.javaClass.simpleName})",
        "Check the path, or that the function given for it opens a new stream on each call; the cause says what failed.", cause,
    )

    private fun changed(label: String, cause: Exception?): KaitConfigurationException = refused(
        label, "it changed between the two times it was read",
        "Send a file that nothing writes to any more, or its bytes.", cause,
    )

    private fun refused(label: String, why: String, instead: String, cause: Exception? = null): KaitConfigurationException =
        KaitConfigurationException("KAIT-E150", "$label was not accepted: $why, so nothing ran. $instead", cause)
}

/** The reading of [source] a file store makes: hashed again, since a path or a function can give other bytes than the first time. */
private class SecondReading(private val source: InputFile) {
    val streams = CopyOnWriteArrayList<Watched>()

    /** What the source threw, to tell it from what the store threw. */
    @Volatile
    var failure: Exception? = null
        private set

    fun open(): InputStream = noting { Watched(source.open()) }.also { streams += it }

    /** Whether the source gave other bytes than those of [part]; a store that stopped reading before their end does not say so. */
    fun changedFrom(part: FileContentPart): Boolean = streams.any { (it.ended || it.count >= part.bytes) && it.hash != part.id }

    private inline fun <T> noting(read: () -> T): T = try {
        read()
    } catch (e: Exception) {
        failure = e
        throw e
    }

    inner class Watched(stream: InputStream) : DigestInputStream(stream, MessageDigest.getInstance("SHA-256")) {
        var count = 0L
            private set
        var ended = false
            private set

        /** The hash of what was read, asked for once the store is done. */
        val hash: String by lazy { hex(messageDigest.digest()) }

        override fun read(): Int = noting { super.read() }.also { counted(if (it < 0) -1 else 1) }

        override fun read(target: ByteArray, offset: Int, length: Int): Int = noting { super.read(target, offset, length) }.also(::counted)

        private fun counted(read: Int) {
            if (read < 0) ended = true else count += read
        }
    }
}

/**
 * What `messageFile` reaches in a model call of [run]: the bytes in the agent's file store of a file that a message of
 * the request names. One that is not stored any more is logged once in a run; what the store throws is kept as a failure
 * of a store, so that a turn stays open and can be resumed.
 */
internal class MessageFileReader(private val files: AgentFiles, private val run: LoopRun?) : MessageFiles() {
    override suspend fun read(part: FileContentPart): ByteArray? {
        val read: suspend () -> ByteArray? = {
            part.run?.let { files.storeOrNull()?.open(it, part.id) }?.let { stream -> withContext(Dispatchers.IO) { stream.use { it.readAllBytes() } } }
        }
        val failures = run?.storeFailures
        val bytes = if (failures == null) read() else failures.noting(read)
        if (bytes == null && run?.goneFiles?.add(part) != false) logMessageFileGone(run?.runId, part)
        return bytes
    }
}
