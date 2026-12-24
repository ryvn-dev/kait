package dev.ryvn.kait.docs.guide.code

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.tools.code.CodeSandbox
import dev.ryvn.kait.tools.code.codeTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

// region calculator
@OptIn(ExperimentalKaitApi::class)
fun calculator(model: ChatModel): SimpleAgent {
    val sandbox = CodeSandbox.docker()
    return createAgent {
        this.model = model
        tools { codeTools(sandbox) }
    }
}
// endregion

// region chart-agent
class Caller(val sheet: Path, val charts: Path)

@OptIn(ExperimentalKaitApi::class)
fun chartAgent(model: ChatModel, sandbox: CodeSandbox): Agent<Caller> = createAgent<Caller> {
    this.model = model
    tools {
        codeTools(
            sandbox,
            onFile = { caller, file ->
                withContext(Dispatchers.IO) {
                    Files.copy(file.path, caller.charts.resolve(file.sha256), REPLACE_EXISTING)
                }
            },
        ) { caller -> listOf(caller.sheet) }
    }
}
// endregion

// region chart-sandbox
@OptIn(ExperimentalKaitApi::class)
fun chartSandbox(): CodeSandbox = CodeSandbox.docker(image = "kait-code-chart:1")
// endregion
