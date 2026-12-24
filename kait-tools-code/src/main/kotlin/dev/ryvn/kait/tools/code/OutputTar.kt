package dev.ryvn.kait.tools.code

import java.io.InputStream
import java.nio.file.Path

/** The most files of one run that are kept. */
internal const val MAX_FILES: Int = 32

/** One file from `/work/out`: [name] is reduced to safe characters, [path] is a name the module made. */
internal class ReturnedFile(val name: String, val path: Path, val size: Long, val sha256: String)

/** What a container sent back. [exitCode] is null when the wrapper never reported one. */
internal class ReturnedOutput(
    val exitCode: Int?,
    val stdout: String,
    val stderr: String,
    val files: List<ReturnedFile>,
    /** Entries that were not kept: over the limits, a link, a device, or a name that is not a plain one in `/work/out`. */
    val leftOut: Int,
    /** False when the stream ended early or was cut at the byte limit. */
    val complete: Boolean,
)

/** Reads the tar stream a container sent back: at most [maxBytes] of it, with its files written into the directory [into]. */
internal fun readOutputTar(
    stream: InputStream,
    into: Path,
    maxBytes: Long,
    maxFiles: Int = MAX_FILES,
): ReturnedOutput = TODO("step 2")
