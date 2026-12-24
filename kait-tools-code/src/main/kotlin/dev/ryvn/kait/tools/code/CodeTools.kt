@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolContract
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolsBuilder
import java.nio.file.Path

/**
 * Experimental: gives the model one read tool, `run_python`, that runs a Python program in [sandbox] and returns its exit
 * code, what it printed and the names of the files it wrote.
 *
 * ```
 * val sandbox = CodeSandbox.docker()
 * createAgent { tools { codeTools(sandbox) } }
 * ```
 *
 * [files] is called for every tool call with the run's context and gives the files the program finds in `/work/in`: hand
 * over only what this caller may see, since the program can return any byte of it. [onFile] gets each file the program
 * left in `/work/out`; it can be called again with the same [CodeFile.id] when a stored result is returned.
 *
 * The model reads at most [maxCharacters] characters of output: the start and the end, with the cut marked. A program
 * that fails, or is stopped at a limit, is an error result the model can read (a [ToolException]).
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
    TODO("step 2")
}

/** Experimental: what [codeTools] guarantees and what it does not; pass the [name] the tool was registered with. */
@ExperimentalKaitApi
public fun codeToolsContract(name: String = "run_python"): ToolContract = TODO("step 2")

/** [text] in at most [maxCharacters] characters: its start and its end, and between them how much was left out. */
internal fun cutMiddle(text: String, maxCharacters: Int): String = TODO("step 2")
