package dev.ryvn.kait.tools.code

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/** One invocation of the fake docker; [name] is the subcommand, `image-inspect`, or `inspect-state` for the state alone. */
internal class DockerCall(val name: String, val arguments: List<String>, val stdin: ByteArray)

/**
 * An executable named `docker` in [directory] that starts no container: it records its arguments and what `start` reads,
 * and answers each subcommand with what the test prepared. A subcommand without an answer fails with exit code 99.
 */
@OptIn(kotlin.io.path.ExperimentalPathApi::class)
internal class FakeDocker(directory: Path) {
    private val root = directory.toAbsolutePath().createDirectories()
    private val answers = root.resolve("answers").createDirectories()
    private val recorded = root.resolve("calls").createDirectories()
    private val released = root.resolve("released")

    /** The directory to put on a PATH. */
    val bin: Path = root.resolve("bin").createDirectories()
    val executable: Path = bin.resolve("docker")

    init {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "There is no POSIX /bin/sh, so the tests with a fake docker command were not run.")
        executable.writeText(script())
        assumeTrue(executable.toFile().setExecutable(true), "A script cannot be made executable here, so the tests with a fake docker command were not run.")
    }

    /** Answers every call of [name]; with [hang] only once the container was killed or removed, or [release] was called. */
    fun answer(name: String, stdout: ByteArray, stderr: String = "", exit: Int = 0, hang: Boolean = false) =
        write(answers.resolve(name), stdout, stderr, exit, hang)

    fun answer(name: String, stdout: String = "", stderr: String = "", exit: Int = 0, hang: Boolean = false) =
        answer(name, stdout.toByteArray(), stderr, exit, hang)

    /** Answers `start` with [megabytes] MB of zeros, as long as they are read and the container was not killed. */
    fun flood(megabytes: Int) {
        answer("start")
        answers.resolve("start/flood").writeText(megabytes.toString())
    }

    /** How many whole megabytes of a [flood] were taken from the fake docker. */
    val flooded: Int get() = root.resolve("flooded").let { if (it.exists()) it.readText().trim().toInt() else 0 }

    /** Answers the next call of [name] alone, before what [answer] says. */
    fun answerOnce(name: String, stdout: String = "", stderr: String = "", exit: Int = 0) =
        write(answers.resolve("$name.once"), stdout.toByteArray(), stderr, exit, hang = false)

    fun release() = released.writeText("")

    /** The calls so far, oldest first. */
    val calls: List<DockerCall>
        get() = recorded.listDirectoryEntries().sortedBy { it.name.toInt() }.filter { it.resolve("arguments").exists() }.map { call ->
            val arguments = call.resolve("arguments").readBytes().decodeToString().split('\u0000').dropLast(1)
            val stdin = call.resolve("stdin")
            DockerCall(nameOf(arguments), arguments, if (stdin.exists()) stdin.readBytes() else ByteArray(0))
        }

    fun calls(name: String): List<DockerCall> = calls.filter { it.name == name }

    /** Drops the recorded calls; the answers stay. */
    fun forget() {
        recorded.listDirectoryEntries().forEach { it.deleteRecursively() }
        Files.deleteIfExists(released)
    }

    private fun nameOf(arguments: List<String>): String = when {
        arguments.firstOrNull() == "image" -> "image-inspect"
        arguments.firstOrNull() == "inspect" && arguments.any { ".State}}" in it } -> "inspect-state"
        else -> arguments.firstOrNull().orEmpty()
    }

    private fun write(answer: Path, stdout: ByteArray, stderr: String, exit: Int, hang: Boolean) {
        answer.deleteRecursively()
        val prepared = root.resolve("preparing").createDirectories()
        prepared.resolve("stdout").writeBytes(stdout)
        prepared.resolve("stderr").writeText(stderr)
        prepared.resolve("exit").writeText(exit.toString())
        if (hang) prepared.resolve("hang").writeText("")
        Files.move(prepared, answer)
    }

    private fun script(): String = """
        #!/bin/sh
        root='$root'
        n=1
        while ! mkdir "${'$'}root/calls/${'$'}n" 2>/dev/null; do
            [ -d "${'$'}root/calls" ] || exit 98
            n=${'$'}((n + 1))
        done
        call="${'$'}root/calls/${'$'}n"
        for argument in "${'$'}@"; do printf '%s\0' "${'$'}argument"; done >"${'$'}call/arguments.part"
        mv "${'$'}call/arguments.part" "${'$'}call/arguments"
        name=${'$'}1
        case "${'$'}name" in
            image) name=image-inspect ;;
            inspect) case "${'$'}*" in *'.State}}'*) name=inspect-state ;; esac ;;
            start) cat >"${'$'}call/stdin" ;;
        esac
        answer="${'$'}root/answers/${'$'}name"
        if mv "${'$'}answer.once" "${'$'}call/once" 2>/dev/null; then answer="${'$'}call/once"; fi
        if [ ! -d "${'$'}answer" ]; then
            echo "the fake docker has no answer for ${'$'}name" >&2
            exit 99
        fi
        case "${'$'}name" in kill | rm) : >"${'$'}root/released" ;; esac
        if [ -e "${'$'}answer/hang" ]; then
            while [ -d "${'$'}root/calls" ] && [ ! -e "${'$'}root/released" ]; do sleep 0.05; done
        fi
        if [ -e "${'$'}answer/flood" ]; then
            sent=0
            while [ "${'$'}sent" -lt "${'$'}(cat "${'$'}answer/flood")" ] && [ ! -e "${'$'}root/released" ]; do
                head -c 1048576 /dev/zero || break
                sent=${'$'}((sent + 1))
                echo "${'$'}sent" >"${'$'}root/flooded"
            done
        fi
        cat "${'$'}answer/stderr" >&2
        cat "${'$'}answer/stdout"
        exit "${'$'}(cat "${'$'}answer/exit")"
    """.trimIndent() + "\n"
}
