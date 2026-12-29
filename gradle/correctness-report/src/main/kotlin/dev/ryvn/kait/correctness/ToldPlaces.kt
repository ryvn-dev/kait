package dev.ryvn.kait.correctness

private fun model(file: String, vararg declarations: String): List<ToldPlace> =
    if (declarations.isEmpty()) listOf(ToldPlace(ToldReader.Model, file)) else declarations.map { ToldPlace(ToldReader.Model, file, it) }

private fun modelPhrases(file: String, declaration: String, vararg phrases: String): List<ToldPlace> =
    phrases.map { ToldPlace(ToldReader.Model, file, declaration, it) }

private fun modelReadsException(file: String, vararg declarations: String): List<ToldPlace> =
    declarations.map { ToldPlace(ToldReader.Model, file, it, inException = true) }

private const val API = "kait-api/src/main/kotlin/dev/ryvn/kait"
private const val CORE = "kait-core/src/main/kotlin/dev/ryvn/kait/core"
private const val MIDDLEWARE = "kait-middleware/src/main/kotlin/dev/ryvn/kait/middleware"
private const val MCP = "kait-mcp/src/main/kotlin/dev/ryvn/kait/mcp"
private const val RAG = "kait-rag/src/main/kotlin/dev/ryvn/kait/rag"
private const val PDF = "kait-rag-pdf/src/main/kotlin/dev/ryvn/kait/rag/pdf"
private const val CODE = "kait-tools-code/src/main/kotlin/dev/ryvn/kait/tools/code"
private const val FILES = "kait-tools-files/src/main/kotlin/dev/ryvn/kait/tools/files"
private const val SHEETS = "kait-tools-sheets/src/main/kotlin/dev/ryvn/kait/tools/sheets"
private const val SQL = "kait-tools-sql/src/main/kotlin/dev/ryvn/kait/tools/sql"
private const val OPENAI = "kait-openai/src/main/kotlin/dev/ryvn/kait/openai"
private const val TEST = "kait-test/src/main/kotlin/dev/ryvn/kait/test"

/** The texts that reach a model through a value or a function of their own, and the files that write a test report. */
internal val toldPlaces: List<ToldPlace> = listOf(
    model("$API/Ports.kt", "unknownTool"),
    model("$API/Structured.kt", "check", "severalObjects", "cleanDecoderMessage"),
    model("$API/ToolArgumentLimits.kt"),
    model("$API/Tools.kt", "admitWith", "allowCheckFailed", "defaultToolErrorText", "withheldToolFailure"),
    modelReadsException("$API/Tools.kt", "approvalNeeded"),
    model("$API/WriteOutcome.kt", "UNKNOWN_FOR_THE_MODEL"),

    model("$CORE/ApprovalCalls.kt", "denialText", "editNotice", "editRefusedNotice", "approvalExpiredText"),
    modelPhrases("$CORE/ApprovalCalls.kt", "decide", "Error: tool call denied"),
    model("$CORE/BuiltInMiddleware.kt", "reasonText"),
    model("$CORE/ChildAgent.kt", "CHILD_INPUT"),
    model("$CORE/ChildCalls.kt", "unfinished", "resultOf", "whatWasWritten"),
    listOf(ToldPlace(ToldReader.Model, "$CORE/ChildCalls.kt", phrase = "KAIT-E135")),
    model("$CORE/ModelCaller.kt", "systemMessages"),
    model("$CORE/ReadToolOutput.kt"),
    model("$CORE/RecordedWrite.kt", "OTHER_WORK", "NOT_DONE", "notDone"),
    model("$CORE/RunLoop.kt", "repairMessage"),
    model("$CORE/StoredLimits.kt", "limitReachedText", "limitReachedReason"),
    model("$CORE/ToolFileKeeper.kt"),
    model("$CORE/ToolGate.kt", "restrictionDenial", "text"),
    model("$CORE/ToolOutputs.kt"),
    model("$CORE/ToolPipeline.kt", "validate", "unknownTool", "callableTools", "AFTER_TIMEOUT"),
    model("$CORE/UnsettledRequests.kt", "NOT_SENT_AGAIN"),
    listOf(ToldPlace(ToldReader.Model, "$CORE/ToolPipeline.kt", phrase = "Arguments for tool")),

    model("$MIDDLEWARE/OldToolResultsMiddleware.kt"),
    model("$MIDDLEWARE/SummarizationMiddleware.kt"),
    model("$MIDDLEWARE/ToolOutputLimitMiddleware.kt"),
    model("$MIDDLEWARE/ToolSearchMiddleware.kt"),
    model("$MIDDLEWARE/ToolTimeoutMiddleware.kt"),

    model("$MCP/McpTools.kt", "quoted", "modelText", "readOn", "exported", "named", "kaitTools"),
    modelPhrases("$MCP/McpTools.kt", "register", "MCP error", "MCP tool", "The HTTP client"),

    model("$OPENAI/UserMessageFiles.kt", "goneLine"),

    model("$RAG/SearchTools.kt"),
    model("$RAG/Sources.kt"),
    model("$PDF/PagesWithoutText.kt"),
    model("$CODE/Texts.kt"),
    listOf("Edit", "FileTools", "Folder", "Page", "Reads", "Text", "Walk", "WriteTools", "Writes").flatMap { model("$FILES/$it.kt") },
    listOf("Budget", "Cells", "CsvFile", "Page", "SheetSource", "SheetTools", "Workbook", "Xml").flatMap { model("$SHEETS/$it.kt") },
    modelReadsException("$SHEETS/Budget.kt", "overLimit", "unreadable"),
    model("$SQL/Page.kt"),
    model("$SQL/SqlTools.kt"),
    model("$SQL/SqliteDatabase.kt", "explain"),

    listOf(
        "CheckPromises", "Counterexample", "CountedDatabase", "CountingSystem", "CrashTest", "HostProcess", "KeptHistories", "MoveSearch", "PromiseDirection",
        "Promises", "SameWork", "SearchMoves", "SqlWork", "StoppedCall", "StoppingDriver", "StoredSteps", "TestCode", "ThisTest", "VerifyWrites",
        "WhereThrown", "WriteBaseline", "WriteFaults", "WriteHistory", "WriteKeys", "WriteSearch",
    ).map { ToldPlace(ToldReader.Agent, "$TEST/$it.kt") },
    listOf(ToldPlace(ToldReader.Agent, "$CORE/NotEstablished.kt")),
).flatten()

/** Texts at those places that none of the two readers acts on. */
internal val notTold: List<ToldPlace> = listOf(
    // A paused or stopped turn asks the model nothing, so these stand only in a result that is thrown away.
    modelPhrases("$CORE/ChildCalls.kt", "execute", "Waiting for", "The run was asked to stop"),
    model("$CORE/ApprovalCalls.kt", "settle"),
    // Thrown to the code that called the tool.
    model("$CORE/ChildCalls.kt", "stopOf"),
    modelPhrases("$CORE/ToolPipeline.kt", "handle", "Tool '"),
    model("$MCP/McpTools.kt", "listTools"),
    modelPhrases("$MIDDLEWARE/SummarizationMiddleware.kt", "beforeModel", "for run", "The model passed"),
    modelPhrases("$SQL/SqlTools.kt", "read", "The query was stopped with its run"),
    // The cause of an unknown outcome, for the application.
    model("$FILES/Writes.kt", "MoveFailed"),
    // Compared or sent elsewhere, never told.
    modelPhrases("$API/Structured.kt", "cleanDecoderMessage", "JSON input"),
    modelPhrases("$CORE/RunLoop.kt", "repairMessage", "no JSON object"),
    modelPhrases("$SQL/SqlTools.kt", "failed", "no such"),
    modelPhrases("$SQL/SqlTools.kt", "describe", "SELECT"),
    model("$SHEETS/Xml.kt", "reader"),
    model("$RAG/SearchTools.kt", "offered"),
    listOf("CountingSystem" to "loseNextAnswer", "MoveSearch" to "made", "SqlWork" to "definition", "StoppedCall" to "timer", "WriteKeys" to "toString")
        .map { (file, declaration) -> ToldPlace(ToldReader.Agent, "$TEST/$file.kt", declaration) },
    // The contract of a tool, which stands in the manifest.
    model("$RAG/SearchTools.kt", "searchToolsContract"),
    model("$SHEETS/SheetTools.kt", "sheetToolsContract"),
    model("$SQL/SqlTools.kt", "sqlToolsContract"),
).flatten()
