@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.Description
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolContent
import dev.ryvn.kait.ToolContract
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolFiles
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.toolFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/**
 * Experimental: gives the model one read tool, `run_python`, that runs a whole Python program in [sandbox] and returns its
 * exit code, what it printed and the names of the files it wrote. The model never gets a file's bytes.
 *
 * ```
 * val sandbox = CodeSandbox.docker()
 * createAgent { tools { codeTools(sandbox) } }                                                // text in, text out
 * createAgent<Caller> { tools {                                                               // files in, files out
 *     codeTools(sandbox, onFile = { caller, file -> save(caller, file) }) { caller -> listOf(caller.sheet) }
 * } }
 * ```
 *
 * **Scope.** [files] is called for every tool call, on `Dispatchers.IO`, with the run's context. Copies of the files it returns
 * are in `/work/in` under their own names; the model cannot name another. The program can return any byte of them, so hand
 * over only what this caller may see. [onFile] gets each file the program left in `/work/out`, also one of a program that
 * failed. It is called again with the same [CodeFile.id] when a stored result is returned, so it must take a repeat. What
 * it throws goes to your application, and the result stays stored. Without [onFile], in an agent's run, each file of a
 * program that succeeded is kept for the run with `toolFile` and named in the result (`AgentResult.files`); the agent's
 * file limits then hold beside the sandbox's, and a file over one of them is an error result.
 *
 * **Read.** The tool is registered as a read, so a call may run again. The same program on the same files under the same
 * limits returns the stored result of its first run while [sandbox] keeps it. When this process ends before the result is
 * stored, the program runs again.
 *
 * **Refused**, each with a text the model reads and no program run: two files with one name, something that is not a file,
 * more bytes than the sandbox's `workSpace`, and a call that finds no free place within the time limit.
 *
 * **Limits.** The sandbox sets them; the model cannot change one. The model reads at most [maxCharacters] characters of what
 * the program printed, the start and the end, with the cut marked, and the names of at most 32 files. One call takes at most
 * twice the sandbox's `timeout` and 60 seconds: up to one `timeout` to wait for a place, one to run, and the rest to create,
 * check and remove the container.
 *
 * **Errors.** A program that fails, runs out of time or runs out of memory is an error result that says which, with what it
 * printed (a [ToolException]). When the daemon fails, the model reads that the sandbox is not available, and your log has
 * the cause. A container that is not what was asked ends the run with a [KaitConfigurationException] (KAIT-E243).
 *
 * Throws [KaitConfigurationException] KAIT-E216 when [maxCharacters] is not 1,000 to 1,000,000, and KAIT-E213 when
 * [name] is one no provider takes.
 */
@ExperimentalKaitApi
public fun <C> ToolsBuilder<C>.codeTools(
    sandbox: CodeSandbox,
    maxCharacters: Int = 20_000,
    name: String = "run_python",
    onFile: (suspend (C, CodeFile) -> Unit)? = null,
    files: suspend (C) -> List<Path> = { emptyList() },
) {
    if (maxCharacters !in 1_000..1_000_000) {
        throw KaitConfigurationException(
            "KAIT-E216",
            "codeTools: maxCharacters must be 1,000 to 1,000,000, but was $maxCharacters. No code tool was registered.",
        )
    }
    val settings = sandbox.settings
    readTool<RunPythonInput, ToolContent>(
        name,
        Texts.description(settings, maxCharacters),
        timeout = settings.timeout * 2 + 60.seconds,
    ) { input, context ->
        val finished = try {
            sandbox.run(input.code, withContext(Dispatchers.IO) { files(context) })
        } catch (e: RunFailure) {
            throw ToolException(name, e.message.orEmpty(), e)
        }
        if (onFile != null) finished.files.forEach { onFile(context, it) }
        val text = Texts.result(finished.run, settings, maxCharacters)
        if (finished.run.exitCode != 0 || finished.run.outOfMemory || finished.run.timedOut) throw ToolException(name, text)
        val kept = if (onFile == null && currentCoroutineContext()[ToolFiles] != null) {
            finished.files.map { toolFile(it.path, it.name, it.mediaType) }
        } else {
            emptyList()
        }
        ToolContent(text).withParts(kept)
    }
}

/** Experimental: what [codeTools] guarantees and what it does not; pass the [name] the tool was registered with. */
@ExperimentalKaitApi
public fun codeToolsContract(name: String = "run_python"): ToolContract = ToolContract(
    module = "kait-tools-code",
    reads = listOf(name),
    guarantees = listOf(
        "Every program gets a new Linux container, asked for with no network, no directory of this machine, no variable of this " +
            "process's environment, a read-only image, and limits on memory, processes, processor time and space.",
        "Before a container starts, what Docker says of it is compared with what was asked. One that differs is removed, no " +
            "program runs in it, and the run fails.",
        "The application sets every limit, the image and the files handed in. The model can change none of them.",
        "The same program on the same files returns the stored result of its first run while that is kept, and does not run again.",
        "A program that fails or is stopped is an error, never an empty result. Output that was cut says so.",
    ),
    notGuaranteed = listOf(
        "A boundary like a virtual machine's: the kernel is shared, and a fault in it, in the container runtime or in the " +
            "daemon can let a program out.",
        "That a returned file or a printed line is safe to open or to follow: the program wrote it.",
        "That the program keeps what it reads to itself: it can return any byte of the files it is given or finds in the image.",
        "One run for each program: when this process ends before a result is stored, the program runs again.",
        "Protection from side channels, such as timing.",
    ),
)

@Serializable
internal class RunPythonInput(
    @Description(Texts.CODE)
    val code: String,
)
