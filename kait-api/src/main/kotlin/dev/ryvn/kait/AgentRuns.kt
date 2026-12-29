package dev.ryvn.kait

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

/**
 * Experimental: returns the versioned agent manifest: how this agent is set up, as JSON. It has the agent's model, tools,
 * restrictions, middleware, limits and stores and the version of Kait, as names, schemas and flags; no key, URL or prompt.
 * [RunRecords.runConfigurations] returns what it was for each start and resume of a run.
 *
 * `notEstablished` lists what this setup leaves open, a row each: its `id`; `where`, the tools, middleware or store it is
 * about, empty for the whole agent; `class`, one of `takenOver` (somebody else answers for it), `weaker` (it holds in
 * part), `cannotBeVerified` (it may hold, and nothing here can tell) and `lost` (it does not hold); `says`, a sentence to
 * read; and `faults`, the faults of `verifyWrites` that can show it. The list is complete over the points this version of
 * Kait knows, not over the application: its conditions see names and flags, never code.
 */
@ExperimentalKaitApi
public fun Agent<*>.manifest(): JsonObject = experimentalCalls.manifest()

/** Experimental: returns the versioned agent manifest as a JSON string. */
@ExperimentalKaitApi
public fun Agent<*>.manifestJson(): String = manifestPrinter.encodeToString(JsonObject.serializer(), manifest())

/** Experimental: runs one turn whose final reply must pass [output]; returns the value with usage and run id. */
@ExperimentalKaitApi
public suspend fun <C, T> Agent<C>.invokeStructuredOutput(
    message: String,
    context: C,
    output: StructuredOutput<T>,
    conversationId: String? = null,
): StructuredResult<T> = experimentalCalls.invokeStructuredOutput(message, context, output, conversationId)

/**
 * Experimental: streams one run under the caller's [runId]; collect it once, since collecting again starts another
 * run with the same id. [conversationId] has no default here, so a call with three arguments is always the
 * stable [Agent.stream]. Unless the runtime overrides [AgentCalls.stream], it renames only the events of
 * [Agent.stream], stamping a copy of each with [runId] and a sequence counted from 0 in emission order; the built-in
 * runtime overrides it so that its run scope, tools and listeners see [runId] too.
 */
@ExperimentalKaitApi
public fun <C> Agent<C>.stream(
    message: String,
    context: C,
    runId: String,
    conversationId: String?,
): Flow<AgentEvent> = experimentalCalls.stream(message, context, runId, conversationId)

/**
 * Experimental: [Agent.invoke] for a message with files, such as a picture, a PDF or a recording; see [UserInput]. The
 * files are checked and saved before the run starts: one over a limit of the agent, of a type it does not allow or that
 * cannot be read throws KAIT-E150 and nothing ran. A type the model's provider cannot send throws KAIT-E212 before
 * anything is sent. `inputGuardrail` middleware checks the text alone, never what a file shows or says.
 */
@ExperimentalKaitApi
public suspend fun <C> Agent<C>.invoke(input: UserInput, context: C, conversationId: String? = null): AgentResult =
    if (input.files.isEmpty()) {
        invoke(input.text, context, conversationId)
    } else {
        experimentalCalls.invoke(input, context, conversationId)
    }

/** Experimental: sends [input], a message with files, to the agent and returns its final answer; see the `Agent.invoke` with a [UserInput] and a context. */
@ExperimentalKaitApi
public suspend fun SimpleAgent.invoke(input: UserInput, conversationId: String? = null): AgentResult = invoke(input, Unit, conversationId)

/**
 * Experimental: [Agent.stream] for a message with files; see [UserInput]. Each collection starts a run, which reads and
 * saves the files again. A file that is refused fails the flow with KAIT-E150 before its first event.
 */
@ExperimentalKaitApi
public fun <C> Agent<C>.stream(input: UserInput, context: C, conversationId: String? = null): Flow<AgentEvent> =
    if (input.files.isEmpty()) {
        stream(input.text, context, conversationId)
    } else {
        experimentalCalls.stream(input, context, conversationId)
    }

/** Experimental: sends [input], a message with files, to the agent and streams the run; see the `Agent.stream` with a [UserInput] and a context. */
@ExperimentalKaitApi
public fun SimpleAgent.stream(input: UserInput, conversationId: String? = null): Flow<AgentEvent> = stream(input, Unit, conversationId)

/** Experimental: runs one turn on a message with files whose final reply must pass [output]; see [UserInput] for the files. */
@ExperimentalKaitApi
public suspend fun <C, T> Agent<C>.invokeStructuredOutput(
    input: UserInput,
    context: C,
    output: StructuredOutput<T>,
    conversationId: String? = null,
): StructuredResult<T> =
    if (input.files.isEmpty()) {
        invokeStructuredOutput(input.text, context, output, conversationId)
    } else {
        experimentalCalls.invokeStructuredOutput(input, context, output, conversationId)
    }

/**
 * Experimental: runs one turn on a message with files and returns the final reply parsed as [T], such as the fields of a
 * photographed receipt; as the `invoke` with a type and a message, with [UserInput] for the files. An agent with a context
 * has `invokeStructuredOutput` for it.
 */
@ExperimentalKaitApi
@OptIn(ExperimentalSerializationApi::class)
@JvmName("invokeStructuredValue")
public suspend inline fun <reified T> SimpleAgent.invoke(
    input: UserInput,
    conversationId: String? = null,
    noinline validator: (T) -> String? = { null },
): T = invokeStructuredOutput(input, Unit, StructuredOutput(serializer<T>(), validator), conversationId).value

/**
 * Experimental: runs [block] as plain Kotlin over managed operations, as one run for the agent's middleware; see
 * [KaitRunScope]. This is the extraction seam strategies share with the built-in loop.
 *
 * [events], when set, receives the scope's [AgentEvent]s inline, one at a time: [AgentEvent.ToolStarted] and
 * [AgentEvent.ToolFinished] for each [KaitRunScope.tools] call, and [AgentEvent.Token] for each text delta of a
 * [ModelPort.stream] call ([ModelPort.complete] sends none). They carry the run id of the scope opened here, child
 * scopes included, and one gapless sequence from 0, as [Agent.stream] does. No terminal event is sent: the scope's
 * return or throw ends it. Nested runs, [KaitRunScope.callAfterApproval] and [KaitRun.callModel] send nothing. An
 * exception [events] throws fails the port call that sent the event.
 */
@ExperimentalKaitApi
public suspend fun <C, T> Agent<C>.runScope(
    context: C,
    events: (suspend (AgentEvent) -> Unit)? = null,
    block: suspend KaitRunScope<C>.() -> T,
): T = experimentalCalls.runScope(context, events, block)

/**
 * Experimental: run scope backed by [executionStore] under the stable
 * [runId], so [KaitRunScope.durableStep] can resume across processes; [events] as in the overload above.
 * Its tool port refuses a write tool declared with [WriteRepeat.NewWrite] when called outside a durable step
 * (KAIT-E218), since a resumed run could reuse its `runId:step:index` key for a different write.
 */
@ExperimentalKaitApi
public suspend fun <C, T> Agent<C>.runScope(
    executionStore: ExecutionStore,
    runId: String,
    context: C,
    events: (suspend (AgentEvent) -> Unit)? = null,
    block: suspend KaitRunScope<C>.() -> T,
): T = experimentalCalls.runScope(executionStore, runId, context, events, block)

/** Experimental: plain Kotlin over managed operations; see the `Agent.runScope` with a context. */
@ExperimentalKaitApi
public suspend fun <T> SimpleAgent.runScope(
    events: (suspend (AgentEvent) -> Unit)? = null,
    block: suspend KaitRunScope<Unit>.() -> T,
): T = experimentalCalls.runScope(Unit, events, block)

/** Experimental: store-backed run scope; see the `Agent.runScope` with a store. */
@ExperimentalKaitApi
public suspend fun <T> SimpleAgent.runScope(
    executionStore: ExecutionStore,
    runId: String,
    events: (suspend (AgentEvent) -> Unit)? = null,
    block: suspend KaitRunScope<Unit>.() -> T,
): T = experimentalCalls.runScope(executionStore, runId, Unit, events, block)
