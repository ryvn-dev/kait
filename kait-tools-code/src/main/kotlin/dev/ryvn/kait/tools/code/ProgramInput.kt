package dev.ryvn.kait.tools.code

import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** A call that has no result, with a text written for the model; the cause is for the log. */
internal class RunFailure(message: String, cause: Throwable? = null) : Exception(message, cause)

private const val BLOCK = 512
private const val MAX_NAME_BYTES = 97

/** A program and the files it gets, read once for their hashes and once more when they are sent. */
internal class ProgramInput private constructor(private val program: ByteArray, private val files: List<InputFile>) {
    private class InputFile(val name: String, val path: Path, val size: Long, val sha256: String)

    /** What names the result: everything that can change what the program does. */
    fun key(imageId: String, settings: DockerSettings): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val conditions = listOf(
            WRAPPER, imageId, settings.runtime.orEmpty(), settings.timeout.inWholeMilliseconds.toString(), settings.memory.toString(),
            settings.cpuLimit.toPlainString(), settings.processes.toString(), settings.workSpace.toString(),
        ).map { it.toByteArray() }
        (conditions + program + files.sortedBy { it.name }.flatMap { listOf(it.name.toByteArray(), it.sha256.toByteArray()) }).forEach { part ->
            digest.update("${part.size}:".toByteArray())
            digest.update(part)
        }
        return digest.digest().hex()
    }

    /** Writes the tar the wrapper unpacks. Throws [RunFailure] before its end when a file is not what was hashed. */
    fun writeTo(stream: OutputStream) {
        stream.entry("main.py", program.size.toLong()) { stream.write(program) }
        files.forEach { file ->
            stream.entry("in/${file.name}", file.size) {
                val sent = try {
                    file.path.digest { bytes, length, total ->
                        if (total > file.size) throw RunFailure(Texts.INPUT_CHANGED)
                        stream.write(bytes, 0, length)
                    }
                } catch (e: Unreadable) {
                    throw RunFailure(Texts.INPUT_CHANGED, e)
                }
                if (sent != file.size to file.sha256) throw RunFailure(Texts.INPUT_CHANGED)
            }
        }
        stream.write(ByteArray(2 * BLOCK))
    }

    companion object {
        fun of(program: String, files: List<Path>, workSpace: Long): ProgramInput {
            val text = program.toByteArray()
            var total = text.size.toLong()
            if (total > workSpace) throw RunFailure(Texts.inputTooLarge(workSpace))
            val names = mutableSetOf<String>()
            val read = files.map { path ->
                if (!Files.isRegularFile(path)) throw RunFailure(Texts.INPUT_NOT_A_FILE, IOException("Not a regular file: $path"))
                val name = path.fileName.toString()
                if (name.toByteArray().size > MAX_NAME_BYTES) throw RunFailure(Texts.INPUT_NAME, IOException("Name over $MAX_NAME_BYTES bytes: $path"))
                if (!names.add(name)) throw RunFailure(Texts.INPUT_TWICE, IOException("Second file named $name: $path"))
                val before = total
                val (size, sha256) = try {
                    path.digest { _, _, size -> if (before + size > workSpace) throw RunFailure(Texts.inputTooLarge(workSpace)) }
                } catch (e: Unreadable) {
                    throw RunFailure(Texts.INPUT_NOT_A_FILE, e)
                }
                total += size
                InputFile(name, path, size, sha256)
            }
            return ProgramInput(text, read)
        }
    }
}

private class Unreadable(cause: IOException) : Exception(cause)

/** The size and SHA-256 of a file; [each] gets every piece with the bytes read so far. */
private fun Path.digest(each: (ByteArray, Int, Long) -> Unit): Pair<Long, String> {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    val stream = try {
        Files.newInputStream(this)
    } catch (e: IOException) {
        throw Unreadable(e)
    }
    stream.use {
        while (true) {
            val read = try {
                it.read(buffer)
            } catch (e: IOException) {
                throw Unreadable(e)
            }
            if (read < 0) return total to digest.digest().hex()
            total += read
            digest.update(buffer, 0, read)
            each(buffer, read, total)
        }
    }
}

private fun OutputStream.entry(name: String, size: Long, content: () -> Unit) {
    val header = ByteArray(BLOCK)
    fun put(offset: Int, text: String) = text.toByteArray().copyInto(header, offset)
    put(0, name)
    put(100, "0000644")
    put(108, "0177776")
    put(116, "0177776")
    put(124, size.toString(8).padStart(11, '0'))
    put(136, "00000000000")
    put(148, "        ")
    put(156, "0")
    put(257, "ustar\u000000")
    put(148, header.sumOf { it.toInt() and 0xFF }.toString(8).padStart(6, '0') + "\u0000 ")
    write(header)
    content()
    write(ByteArray(((BLOCK - size % BLOCK) % BLOCK).toInt()))
}
