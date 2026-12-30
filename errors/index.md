# Errors

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

Every Kait failure is a `KaitException` whose message starts with a stable code, such as
`KAIT-E225: openAi has no apiKey ...`. The code is also on the exception as `code`, and the Ktor routes send it in
the error body. Each code has an entry here, with an address of its own that ends in `#kait-e225`.

From 0.3.0-alpha.1 a stack trace prints that address after the message: `toString()` of the exception adds it, `message`
does not have it. Logback before 1.5.22 and Log4j before 2.25 print the message only.

An entry says what the code means, in the words of the error table of the [design document](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/DESIGN.md), and then what
to do; a test fails when the two pages differ. How the Ktor routes answer each failure over HTTP:
[Ktor error mapping](https://ryvn-dev.github.io/kait/ktor-errors/index.md).

## Runs (KAIT-E1xx)

### KAIT-E100

Reserved; no Kait exception carries it, since every subclass names its own code.

**What to do:** Nothing; you will not see it.

### KAIT-E101

Max steps exceeded (`MaxStepsExceededException`).

**What to do:** The model used every round `maxSteps` allows (default 8) without a final answer. The message names the
tools the last rounds asked for; `exception.messages` holds the conversation so far. Tell the causes apart there
first: a tool that keeps answering with an error needs its cause fixed; a call repeated after a good result needs a
clearer tool description or result, or a system prompt that says when to stop. Only when every round made progress,
split the task or raise `maxSteps`. The calls that ran are not undone: [`completedToolCalls`](https://ryvn-dev.github.io/kait/completed-tool-calls/index.md)
names them.

### KAIT-E102

Limit exceeded (`LimitExceededException`).

**What to do:** A call limit was reached: `maxProviderAttempts` (64 unless you set it, retries and child agents
included), or a `modelCallLimitMiddleware` or `toolCallLimitMiddleware` you added, which the message names as
`limits.declared` of `agent.manifest()` does (`toolCalls:search#1`). Find out first what used the calls: retries of a
failing provider, a tool that keeps answering with an error, a call repeated after a good result, or child agents.
Raise the limit only when the task needs more calls. `budgetTotalTokens#1` is a `budgetMiddleware(maxTokens, key)`: every
run with the same key used the tokens together, so start the work again in the next period of the key.

### KAIT-E103

Run timeout, or one model call over `modelCallTimeout` (`KaitTimeoutException`; `perModelCall` tells them apart).

**What to do:** Raise `timeout` (whole run, default 120 seconds) or `modelCallTimeout` (each provider request), or
make the work shorter. When the whole run's timeout cut off a model call or a tool, the message names it, a tool by
its name and never its arguments, and the limit that bounds it alone: `modelCallTimeout` or `toolCallTimeout`. A write
tool cut off this way may have taken effect: the message names each one with its idempotency key, and with its step
when it has one. Do not repeat it under another key; ask the other system by that key first, and
[reconcile the step](https://ryvn-dev.github.io/kait/durable-steps/index.md#reconciling-a-started-step) before you resume the run.

### KAIT-E104

Tool failure (`ToolException`).

**What to do:** Your tool threw. The model reads that the tool failed and may try again; with
`throwOnToolError = true` the run fails instead. From a write tool, throw `ToolException` only when the write did not
happen; any other exception is an unknown outcome (KAIT-E123). See [Tools](https://ryvn-dev.github.io/kait/guide/tools/index.md#when-a-tool-fails).

### KAIT-E105

Structured output invalid (`StructuredOutputException`).

**What to do:** Read `causeKind`, `field` and `rawReply` on the exception, then change the prompt or the data class,
or raise `structuredRepairAttempts`. The Ktor routes answer it with `retryable: false`, because the run already asked
the model again as often as that setting allows. See
[Structured output](https://ryvn-dev.github.io/kait/guide/structured-output/index.md#when-the-output-stays-invalid).

### KAIT-E106

Checkpoint save failure, or `resume` of a turn whose answer exists but which stopped where its history save or its
`afterAgent` hooks may already have happened; the turn keeps its state (`CheckpointException`).

**What to do:** The run has its answer, in `exception.result`, but its history was not saved, or may not have been.
Check the checkpointer's store. A turn from `start` keeps its state: `resume` it once the store works, which saves the
history once when the checkpointer checks versions, and not again when it finds that the save had landed. A turn that
stopped where its `afterAgent` hooks may already have run, or whose save without versions is not found in the
conversation, runs neither again, and every `resume` of it throws this code: check the conversation and what the hooks
did, then end the run with `finishRun`. A middleware class counts as one with an `afterAgent` hook until it overrides
`runsAfterAgent` with `false`. A run that 0.2.0-alpha.1 or 0.2.0-alpha.2 left this way: [how to tell it and end
it](https://ryvn-dev.github.io/kait/production/index.md#a-run-that-02-left-answered-and-unfinished). See [approval in the loop](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md).

### KAIT-E107

Cleanup timeout (`CleanupTimeoutException`).

**What to do:** An `afterAgent` hook ran longer than `cleanupTimeout` (default 10 seconds). Make the hook faster, or
raise the bound.

### KAIT-E111

Run budget reached (`BudgetExceededException`).

**What to do:** The token or cost ceiling of `budgetMiddleware` or `withBudget` was reached; the message says which of
the two. Make the run use less, or raise the ceiling.

### KAIT-E112

Guardrail tripwire (`GuardrailTripwireException`).

**What to do:** Your input or output guardrail check failed the run. Answer the user as your application decides.

### KAIT-E113

Tool timeout (`ToolTimeoutException`).

**What to do:** A tool call ran longer than `toolTimeoutMiddleware` allows, or one run of its handler longer than the
tool's own `timeout` or else the experimental `toolCallTimeout`. Make the tool faster, or raise the bound; a read
retries a timed-out run under `ToolRetryPolicy.Transient`, and a write that ran over without it ends as KAIT-E123.

### KAIT-E114

Tool call denied at the gate (`ToolDeniedException`).

**What to do:** A tool's `allow` check or a `restrictTools` rule denied the call; the exception reaches you only with
`throwOnToolError = true`. The message has the reason. When it says that an earlier write of a durable turn is still
unsettled, find out what that write did and record it with `reconcileCompleted` or `reconcileFailed`; then the same call
can go ahead.

### KAIT-E117

Model refused the request, or the provider's content filter cut a reply that had to be a typed answer
(`ModelRefusalException`).

**What to do:** The provider marked the reply as a refusal or its filter stopped it. Show the user a message, or
change the request.

### KAIT-E118

Write tool produced a blank idempotency key (`KaitConfigurationException`).

**What to do:** Make the tool's `idempotencyKey` function return a non-blank key, the same one for the same logical
write.

### KAIT-E119

Tool call changed after the policy gate approved it (`KaitConfigurationException`).

**What to do:** A `wrapToolCall` middleware changed the call that the gate allowed. Do not change the tool or its
arguments in `wrapToolCall`; rewrite arguments in `afterModel`, before the gate runs.

### KAIT-E120

wrapToolCall called its handler more than once, or outside the call: before the policy gate approved it or after it
finished; the tool not executed for that call of the handler (`KaitConfigurationException`).

**What to do:** Call the `handler` of `wrapToolCall` at most once, and during `wrapToolCall`, not later. To retry a
tool, declare a retry policy on it.

### KAIT-E121

Answer rejected by afterModel, maxReasks exhausted (`AnswerRejectedException`).

**What to do:** Your `afterModel` check rejected more answers than `maxReasks` allows. `exception.feedback` has the
last reason: change the prompt or the check when the model cannot satisfy it, or raise `maxReasks` when more tries
help.

### KAIT-E122

reask misuse: blank feedback, stale turn, stream without streamOnlyAcceptedText, or appended user message; or an
afterModel hook that deleted or blanked the answer (`KaitConfigurationException`).

**What to do:** Fix the `reask` call the message names: give non-blank feedback, reask only the current turn, set
`streamOnlyAcceptedText = true` before reasking in a stream, do not append a user message, and keep an assistant
message: to refuse the answer, call `reask`.

### KAIT-E123

Write outcome unknown, or a durable step's block failed without saying whether its effect happened; reconcile intent
identity before retry (`UnknownToolOutcomeException`).

**What to do:** The write may or may not have happened. Ask the system you write to, by the call's idempotency key
(`intentId`), before trying again. Repeat it only once that system says that it did not take effect, which a first
"not found" [does not say](https://ryvn-dev.github.io/kait/durable-steps/index.md#when-the-other-system-has-no-record-of-it), and never under a new key. For
a durable step, `toolName` is the step id: reconcile the step, and throw `ToolException` from its block where you know
nothing took effect. In a run with an execution store,
[`runRecord(runId)`](https://ryvn-dev.github.io/kait/durable-steps/index.md#what-happened-to-this-run) lists every write whose outcome is unknown and says
what to do next. See [durable steps](https://ryvn-dev.github.io/kait/durable-steps/index.md#when-the-block-throws). Before you release,
[`verifyWrites`](https://ryvn-dev.github.io/kait/guide/verify/index.md) in `kait-test` searches this write under stops, lost replies and repeats. The model
reads only `forTheModel`: not to do it again, to tell the user that it is not known whether it was done and has to be
checked, and not to say that it was processed or started.

### KAIT-E124

Conversation version conflict; stale save rejected, turn not re-run (`ConversationVersionConflictException`).

**What to do:** Another turn on the same conversation was saved first. Reload the conversation and send the turn again
if your tools allow it, or route each conversation to one agent instance. A turn that was started with a run id stays
open: `finishRun(runId)` closes it. See [memory](https://ryvn-dev.github.io/kait/guide/memory/index.md#concurrent-calls-on-one-conversation).

### KAIT-E125

`KaitRun.callModel`, or a run scope's model or tool port, called after its run ended or from outside the run's
coroutines, or a call limit middleware called outside a run; nothing called (`KaitConfigurationException`).

**What to do:** Call it only while its run is active, from the run's own coroutines; pass a limit middleware to an
agent.

### KAIT-E126

Execution store change refused, a step was started and its outcome is not recorded, so it is not started again and no
turn ends over it (`StepOutcomeUnknown`, which names the step), a run was finished over a started step and takes no
record of it any more (`RunFinished` with the step), an approval expired before it was decided or used, the
application's approver rule refused a decider (the approval stays pending), a recorded approval step was asked for under
another binding (no result returned), an approval step is still leased to another process (`StepRunning`), another
worker holds a live run lease (`StepRunning` without a step; `leaseUntil` says when that lease ends), a write of a
leased run was recorded as failed before the write's own lease ended (`StepRunning` with the step), a leased run was
changed from outside a live lease of it (`StaleVersion` without an expected version), the database aborted every try of
a change because of other transactions, while nobody changed the run (`StaleVersion`, and the message says so), a step's
start would take a total over its limit (`LimitReached`), someone asked for the run to stop, so no further step of it
starts (`StopRequested`), or `resume` named a run the store does not have or one started for another owner
(`RunNotFound`, the same for both); nothing written, reload the run before deciding again; a durable step's owner gets
it when a reconciler recorded the step first, though the owner's effect happened (`ExecutionConflictException`).

**What to do:** Read the reason on the exception, reload the run, and decide again;
[`runRecord(runId)`](https://ryvn-dev.github.io/kait/durable-steps/index.md#what-happened-to-this-run) says what the run did and what to do next. For
`StepOutcomeUnknown`, do not repeat the call under a new step id or version: ask the other system by your idempotency
key, [reconcile the step](https://ryvn-dev.github.io/kait/durable-steps/index.md#reconciling-a-started-step), then `resume` the turn or open the scope
again. `unknown` on the exception has that key, why the outcome is not known and since when. Who reconciles a step that
somebody else settled already gets this code too, and the first answer stands. The process that made the call can get
it at once (`startedHere` is true on the exception), while the other
system may still be working on the call: a "not found" is then
[not yet an answer](https://ryvn-dev.github.io/kait/durable-steps/index.md#when-the-other-system-has-no-record-of-it), so never record "not sent" on the
first one. A `resume` over a write of an earlier model step without a recorded end is refused before any model or tool
is asked, so repeating the `resume` changes nothing. For `RunFinished` with a step, keep the other system's answer in
your own records. When a call's binding is not the approved one (`ApprovalBindingMismatch`), the exception's
suppressed exception names what differs: for the principal or the tenant, resume with the context of the user who
started the turn, not of the approver; for the domain version, start a new turn on current data; for a
`callAfterApproval`, pass the values the approval was requested with. An expired approval needs a new request: the
model may call the tool again. For `RunNotFound`, check the run id and the owner. In a turn, `LimitReached` never
reaches you: the model reads that the call was refused. For `StopRequested`,
[`store.runStop(runId)`](https://ryvn-dev.github.io/kait/durable-steps/index.md#stopping-a-run) says who asked, why and what the run did: resume it if the
request is resumable, and otherwise do new work under a new run id. When the message says that other transactions kept
changing a row or kept the database locked, nothing is wrong with the change: make the same store call again, or
`resume` the turn or open the scope again when Kait made the call. For a run lease, try again once the
other worker's lease ended (at most 30 seconds after it stops renewing), or continue the run in a new `withRunLease`;
see [durable steps](https://ryvn-dev.github.io/kait/durable-steps/index.md#run-leases). For a write you recorded as failed too early, ask the other system
again after `leaseUntil`; `reconcileCompleted` is accepted before that. See [approval in the loop](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md).

### KAIT-E127

Durable step recorded as failed: its block said nothing took effect or someone recorded a failure, and Kait cannot
check either; not run again, so ask the other system before running the work under a new step id or version
(`DurableStepFailedException`, experimental).

**What to do:** Check the other system, then run the work under a new step id or version. See
[durable steps](https://ryvn-dev.github.io/kait/durable-steps/index.md).

### KAIT-E128

Observer needs run events no longer kept; nothing skipped, the first missing sequence is named
(`RunEventGapException`, experimental, outcome `BudgetExceeded`).

**What to do:** The events from the named sequence on are gone. Read the run's current state instead of resuming the
event stream. See [events](https://ryvn-dev.github.io/kait/events/index.md).

### KAIT-E129

Run id already started with a different request; this request not run (`RunStartConflictException`, experimental,
outcome `ConfigurationError`).

**What to do:** Use a new run id for a new request; send the same request to reuse a run id.

### KAIT-E130

Run cancelled before it finished; started tools may have taken effect (`RunCancelledException`, experimental, outcome
`UnknownOutcome`).

**What to do:** Check the writes the run started, by their idempotency keys, before you run the request again under a
new run id.

### KAIT-E131

Run registry full of unfinished runs, or closed for a shutdown; this run not started, retry later
(`RunCapacityException`, experimental, outcome `BudgetExceeded`).

**What to do:** Retry after a run finishes, or on another instance when this one is stopping; or give the
`RunRegistry` a higher `maxRuns`.

### KAIT-E132

Durable step's recorded result is not `{"v":1,"result":...}` or does not decode with the step's serializer; not
returned and the step not run again, correct the record. Or the block returned a value the serializer cannot encode:
no result recorded, the step stays started and its effect may have happened. The same two for a read step, whose
record names its kind, version and input too; there a value that cannot be encoded is recorded as a failure
(`KaitConfigurationException`, experimental).

**What to do:** Correct the stored record so it is `{"v":1,"result":...}` and decodes with the step's serializer. When
the message says that the returned value could not be encoded, return a value the serializer encodes, such as a finite
number, ask the other system what happened, and [reconcile the step](https://ryvn-dev.github.io/kait/durable-steps/index.md#reconciling-a-started-step). For
a read step, whatever the message says, raise the step's version instead: its block has no outside effect.

### KAIT-E133

Durable step's record is bound to other input than this call's `boundTo`, or has no binding (an earlier alpha's or a
hand-written record); the block not run and no recorded result returned, reconcile a step left started first, then use
a new step id, version or run id for new input. The same for a read step, and for a step id and version whose record
another kind of step wrote: a read step, a durable step or a tool call (`KaitConfigurationException`, experimental).

**What to do:** First look at the recorded step in `loadRun(runId)`. When it is started and has no outcome, its call
may have happened: ask the other system and [reconcile the step](https://ryvn-dev.github.io/kait/durable-steps/index.md#reconciling-a-started-step) first,
since the same work under another step id, version or run id could repeat it. Then, for new input, use a new step id,
step version or run id. When the message names another kind of step, give each piece of work its own step id.

### KAIT-E134

`ToolAdmission.Admitted.execute` called a second time; the handler not run again, call `Tool.admit` again to retry
(`KaitConfigurationException`, experimental).

**What to do:** Call `Tool.admit` again, which checks the call again, and execute the new admission with the same
idempotency key.

### KAIT-E135

A tool declared with `requireApproval` reached by a call that cannot pause for a person: `invoke` or `stream` (before
any tool of the step runs), a run scope's tool port, `ManagedTool.call` or `asUnmanagedPort` (its result); or a
`childAgent` called by `invoke`, `stream` or a run scope's tool port, or beside another call of its step (its result);
not run, use `start` and `resume`, or `callAfterApproval` in a run scope; or a tool declared with `requireApproval`
given to kait-mcp's `kaitTools`, which then exports no tool (`KaitConfigurationException`, experimental).

**What to do:** Run the turn with `start` and `resume`, or call the tool with `callAfterApproval` in a run scope. See
[Approval by a person](https://ryvn-dev.github.io/kait/guide/approval/index.md) and
[Delegating to another agent](https://ryvn-dev.github.io/kait/guide/delegation/index.md#limits).

### KAIT-E137

`resume` or `streamResume` of a run no turn started (a run scope's run, say); nothing recorded or run
(`KaitConfigurationException`, experimental).

**What to do:** Resume only runs that `start` or `streamTurn` started; continue a run your own code wrote with
`runScope`.

### KAIT-E138

`resume` or `streamResume` of a turn whose state this version cannot read: damaged, or written in another format;
nothing recorded or run, the run cannot be resumed; read its approvals and steps with `loadRun` before the work is
started again (`KaitConfigurationException`, experimental).

**What to do:** When a newer version of Kait wrote the turn, resume it with that version. Otherwise read its approvals
and steps with `loadRun(runId)` first, because its writes may have happened:
[reconcile](https://ryvn-dev.github.io/kait/durable-steps/index.md#reconciling-a-started-step) a step without an outcome, end the run with `finishRun`, and
only then start the work again under a new run id.

### KAIT-E139

A decision for an approval the run does not have, or no longer waits for because the child agent's work that asked for
it has ended or is gone; that decision changes nothing and nothing is run. The message says which of the two it is
and, for the second, the run's status (`KaitConfigurationException`, experimental).

**What to do:** Pass decisions only for the run's pending approvals, as `pendingApprovals` lists them. When it lists
none, `resume` the run without a decision.

### KAIT-E140

An approval with changed arguments for a tool not declared `editable`, or arguments that do not decode as the tool's
input; none of the call's decisions recorded, nothing run (`KaitConfigurationException`, experimental).

**What to do:** Approve the call as requested, or declare the approval `editable`; changed arguments must decode as
the tool's input.

### KAIT-E141

Request body over the Ktor plugin's `maxRequestBytes`, by its Content-Length or while it is read, or a chat `message`
over `maxMessageChars`; answered 413 `payload_too_large` by the built-in routes, nothing run (kait-ktor, experimental;
no exception carries it).

**What to do:** Send a smaller request, or raise `maxRequestBytes` (default 1 MiB) or `maxMessageChars`
(default 100000) in `install(Kait)`.

### KAIT-E142

Tool-call arguments over 1048576 characters or nesting objects and arrays deeper than 64 levels, whichever model or
MCP client sent them: the tool does not run, the call keeps no arguments, and the model reads why as the call's
`argumentsError`; `ApprovalDecision.approve` with such arguments fails (`KaitConfigurationException`, experimental),
and the `kaitTurns` decision routes answer 400 `bad_request` and record nothing.

**What to do:** Nothing in a model call: the model reads why and may call again with smaller arguments. For a
`kaitTurns` decision, send smaller arguments.

### KAIT-E143

The execution store failed in a call for one run: it lost its connection, could not open one, or its database failed,
so the change may or may not be stored; a turn keeps its state. The record of a step's outcome or of a run event is
tried three times, any other call once; with a `step`, what the step did is recorded nowhere unless `loadRun` shows
it, and a step left started is never run again (`StoreConnectionException`, experimental).

**What to do:** Find out why the store failed. When the message says that a table is missing, call `createSchema()` on
the store at start-up ([schema](https://ryvn-dev.github.io/kait/stores/index.md#execution-schema)). A turn is not finished by it: `resume` it once the store
answers. When the exception has a `step`, its outcome may be recorded nowhere: ask the other system by your idempotency
key and [reconcile the step](https://ryvn-dev.github.io/kait/durable-steps/index.md#reconciling-a-started-step) first. Do not repeat a call to the store
yourself: load the run with `loadRun`, or read [`runRecord(runId)`](https://ryvn-dev.github.io/kait/durable-steps/index.md#what-happened-to-this-run), and
decide from what it holds.

### KAIT-E146

A write in the block of a read step, which may run again: a write tool or child agent called there by any path,
`durableStep`, `recordedWrite` or `callAfterApproval`; it did not run and its allow check was not asked
(`KaitConfigurationException`, experimental).

**What to do:** Do the write after the `readStep` call, with what it returned, in a `durableStep` when it must not be
lost or repeated. See [read steps](https://ryvn-dev.github.io/kait/durable-steps/index.md#read-steps).

### KAIT-E147

The block of a read step ended and the store refused or failed to record how: done, not stored, and it may run again;
no result returned, and a turn keeps its state (`ReadStepNotStoredException`, experimental).

**What to do:** Look at the cause. For a KAIT-E143, open the run again under the same run id once the store answers.
For a KAIT-E126, another process changed, finished or leased the run: load it with `loadRun`, and use what it
recorded. The next `readStep` call returns a stored result, or runs the block again and bills its model calls again.

### KAIT-E148

Read step recorded as failed: its block threw `ToolException` or `ToolDeniedException`, failed on every attempt of its
retry policy, or returned a value that cannot be encoded; not run again (`ReadStepFailedException`, experimental).

**What to do:** Fix the cause that the message and `failure` name, then raise the step's version. A read step has no
outside effect, so there is nothing to ask another system.

### KAIT-E149

An agent was asked for a conversation by code of its own run that holds it, such as a tool or a hook, so the call would
wait for its own caller; that call did nothing (`KaitConfigurationException`).

**What to do:** Pass another `conversationId`, or none, for the call inside the run, or make it after the run has ended.

### KAIT-E150

A file sent with a message is over a limit of the agent, of a media type it does not allow, or cannot be read; the run
did not start and no model was asked (`KaitConfigurationException`, experimental).

**What to do:** The message names the file by its place and says why. Send a smaller file or fewer of them, or raise
`maxFileBytes`, `maxFilesPerRun` or `maxFileBytesPerRun`; add the type to `fileMediaTypes`. For a file that could not
be read, look at the cause, and check that a function given to `InputFile.of` opens a new stream on each call; see
[Files](https://ryvn-dev.github.io/kait/guide/files/index.md#sending-files-with-a-message).

## Configuration and registration (KAIT-E2xx)

### KAIT-E207

Non-object or unsupported schema root for tool input / structured output.

**What to do:** Use a `@Serializable` data class with named fields; wrap a single value, a list or a string in one.

### KAIT-E209

Write tool declares tool retry with `repeat = WriteRepeat.NewWrite`.

**What to do:** Give the tool an `idempotencyKey` function, or remove the retry: without a key, a retry could repeat
the write.

### KAIT-E210

conversationId passed without a checkpointer; history would be lost. Also `callAfterApproval` or `durableStep` in a
run scope without an execution store (experimental).

**What to do:** Set `checkpointer` on the agent, or leave out `conversationId`. In a run scope, give it an execution
store.

### KAIT-E211

External side-effecting tool registered without allow or without an idempotency key choice, or an external read
(`writes = false`, or `readOnly` in `mcpTools`) registered with an approval (`KaitConfigurationException`).

**What to do:** Pass an `allow` check and either an `idempotencyKey` function or `repeat = WriteRepeat.NewWrite`.
When the message names `unknownOnError` or `idempotencyKeys` of `mcpTools`, that parameter names a tool that is no
imported write: correct the name, or take the tool out of `readOnly` if it writes.

### KAIT-E212

Content part the provider cannot send, such as a file of a type it does not take; refused instead of dropped, and
nothing was sent (`KaitConfigurationException`).

**What to do:** Send only files and parts the provider supports, or convert them first;
[Files](https://ryvn-dev.github.io/kait/guide/files/index.md#what-openai-gets-for-a-file) lists what `openAi(...)` sends. When the agent moved to a provider
that cannot send a file its conversation already holds, every later turn is refused too: go on in a new conversation.

### KAIT-E213

Tool name does not match `^[a-zA-Z0-9_-]{1,64}$`, at registration or MCP import (`KaitConfigurationException`).

**What to do:** Rename the tool: letters, digits, `_` and `-`, at most 64 characters.

### KAIT-E214

Retry setting rejected: `initialBackoff`, `maxBackoff` or `maxRetryAfter` not positive and finite, `maxBackoff` under
`initialBackoff`, or `maxRetries` negative; the retry middleware or `ToolRetryPolicy.Transient` was not built
(`KaitConfigurationException`).

**What to do:** Pass a positive, finite wait, a cap no smaller than the first wait, and a count of zero or more.

### KAIT-E215

A run scope's operation id reused for a different tool or different arguments; that call not executed
(`KaitConfigurationException`).

**What to do:** Use a new operation id for a different call.

### KAIT-E216

Agent builder setting rejected: no model, a count or timeout out of range, a blank or repeated restriction name, two
tools with one name (at registration or build), a tool declared with `requireApproval` or `limitTotal`, or a
`budgetMiddleware` with a `key`, and no `executionStore`, the maximum of such a limit out of range, a
`toolCallLimitMiddleware` for a tool the agent does not have, an `oldToolResultsMiddleware` with a write tool or a
`keepExchanges` under 1, a `requireApproval` `expiresIn` or `lease` that is not positive and finite, a kait-mcp
`callTimeout` or `kaitMcpTimeouts` `longest`, a `fileTools`, `sqlTools`, `sheetTools`, `SheetFile` or `readPdf` limit
or a `codeTools` or `CodeSandbox.docker` setting out of range, or a `childAgent` whose store has no run leases or is not its
parent's, or that nests more than 8 deep; nothing built (`KaitConfigurationException`).

**What to do:** Fix the setting the message names; the defaults are in [Production](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults).

### KAIT-E217

`createSchema()` or `migrateSchema()` of a JDBC store found a table without the columns this version reads and writes
(or, for the conversation tables, without `conversation_id` as its key), a schema marker with another version, a table
already there that the move of older tables makes, a run lease
row it cannot read, a conversation table without a marker, or a PostgreSQL conversation table name whose last part is
over 56 characters; or a `JdbcFileStore` was used before its two tables were made; or a store read a stored row whose
payload format, fields or state it does not know; nothing created or changed (`KaitConfigurationException`,
kait-store-jdbc, experimental).

**What to do:** The message names the table and the columns or version it expected, or the row's id and the field or
format it could not read, never the stored text. Execution store tables of version 3 to 6 move to this version with
`JdbcExecutionStore.migrateSchema()`, and conversation tables of version 1 with
`JdbcConversationStore.migrateSchema()`, each called before `createSchema()`. Which processes to stop first, and what
going back takes: [Upgrading JDBC tables](https://ryvn-dev.github.io/kait/compatibility/index.md#upgrading-jdbc-tables). The tables
of a `JdbcFileStore` are made by `createSchema()` and `migrateSchema()` of `JdbcExecutionStore`, or by
`JdbcFileStore.createSchema()` for a file store of its own. Otherwise point the store at a database this version created.

### KAIT-E218

Write tool declared with `repeat = WriteRepeat.NewWrite` called through the tool port of a run scope with an execution
store, outside `durableStep`; not executed, pass a key function or call it inside `durableStep`
(`KaitConfigurationException`, experimental).

**What to do:** Give the write tool an `idempotencyKey` function, or call it inside `durableStep`.

### KAIT-E219

`start`, `resume` or `streamTurn` of an `Agent` whose runtime does not override them, a message with files given to a
runtime that takes none, or a `childAgent` or `recoverTurns` given an agent that `createAgent { }` did not build;
nothing run (`KaitConfigurationException`, experimental).

**What to do:** Use an agent from `createAgent { }` in kait-core, whose runtime supports turns and files.

### KAIT-E220

`start`, `resume`, `streamTurn` or `streamResume` of an agent without an execution store, or `recoverTurns` of an agent
without one or on a store without run leases; nothing run, set `executionStore` (`KaitConfigurationException`,
experimental).

**What to do:** Set `executionStore` in `createAgent { }`. For `recoverTurns`, use `JdbcExecutionStore`, or implement
`RunLeases` in your store; one that wraps another store forwards them ([Wrapping a store](https://ryvn-dev.github.io/kait/stores/index.md#wrapping-a-store)).

### KAIT-E221

`resume` under another agent setup than the turn paused under: a paused call's tool missing or declared otherwise
(schema, write flag, approval, or no `onlyWhen` any more for a call it needed no person for), a child agent whose tools
changed, or a decision for a tool not declared with `requireApproval`, or `recoverTurns` met a turn of another
configuration or one started without a lease; nothing recorded or run, resume with the agent that started the turn
(`KaitConfigurationException`, experimental).

**What to do:** Resume with the same agent setup that started the turn. `recoverTurns` returns such a turn as `Refused`
and goes on with the others: pass `evenWithChangedAgent = true` when every turn of the store is this agent's, and
continue a turn that Kait 0.3 or earlier started with `resume` once its process is gone
([Recovering turns](https://ryvn-dev.github.io/kait/durable-steps/index.md#recovering-turns)).

### KAIT-E222

`start` or `streamTurn` without an owner, of an agent with a tool declared with `requireApproval` or a child agent;
nothing run, pass `owner = TurnOwner(principal, tenant)` from the authenticated session (`KaitConfigurationException`,
experimental).

**What to do:** Pass `owner = TurnOwner(principal, tenant)` from your authenticated session.

### KAIT-E223

An execution store that does not record an approval with changed arguments (the default `approveWithArguments`);
nothing decided (`KaitConfigurationException`, experimental).

**What to do:** Use a store that implements `approveWithArguments`, as `InMemoryExecutionStore` and
`JdbcExecutionStore` do, or approve the call as requested.

### KAIT-E224

`openAi(...)` or `OpenAiChatModel` with an `apiKey` and a plain `http` `baseUrl` to a host other than this machine
(`localhost` or a loopback address), which would send the key unencrypted, unless the experimental
`openAi(..., allowKeyOverHttp = true)` opts in; thrown at construction, nothing sent (`KaitConfigurationException`).

**What to do:** Use an `https` `baseUrl`. On a network you trust, opt in with `allowKeyOverHttp = true`.

### KAIT-E225

`openAi(...)` or `OpenAiChatModel` without an `apiKey` for OpenAI's own host, `api.openai.com`, which needs one, while
`OPENAI_API_KEY` is unset or blank, or an `ApiKey` built from a blank value; thrown at construction, nothing sent.
Other base URLs need no key (`KaitConfigurationException`).

**What to do:** Set `OPENAI_API_KEY` in the shell that runs the program (`export OPENAI_API_KEY=...`), or pass
`apiKey = ApiKey(...)`. The variable is read for `https://api.openai.com` only. A server that needs no key takes its
own `baseUrl`.

### KAIT-E226

`kait-ktor` install or route registration rejected: `install(Kait)` with a non-positive `heartbeatInterval` or a
request limit below 1, or a `kaitAgent`, `kaitRuns` or `kaitTurns` route registered without the plugin, an agent or
the principal resolver it needs, with an invalid path, or with the same turns and approvals path
(`KaitConfigurationException`).

**What to do:** Fix the setting the message names: install `Kait` before the routes, set `agent` and `principalId` (or
`allowAnonymous = true` for a local single-user app), and use a valid path. See [Ktor](https://ryvn-dev.github.io/kait/guide/ktor/index.md).

### KAIT-E227

A JDBC conversation store found versions it cannot trust: a high-water row that is negative, at the largest version,
or not equal to the stored conversation's version, or, in `migrateSchema()`, conversation and high-water rows that do
not match; nothing saved or changed (`KaitConfigurationException`, kait-store-jdbc, experimental).

**What to do:** The tables were changed outside the store. With the writers stopped, compare them with a backup and
correct them: a high-water row is never below its conversation's last version and is never lowered. A conversation at
the largest version needs a new id. See [stores](https://ryvn-dev.github.io/kait/stores/index.md#conflicts).

### KAIT-E228

A run record could not be written or read: an event for `appendRunEvent` that is not a runtime event of the record
format (a store kind, an unknown kind or field, a value of the wrong type, a move the transition table does not have,
an event id that is not a UUID), an event id already recorded with other content, a stored record this version cannot
replay (another format or table, a gap or a repeat in the sequences, a move from the wrong state), or a JDBC run with
no record head; nothing recorded or changed, and the message names no value it refused (`KaitConfigurationException`,
kait-core and kait-store-jdbc, experimental).

**What to do:** For an event you append, send `{"v":1,"kind":...,"data":{...},"refs":{...}}` with a new UUID, and
repeat an id only to send the same event again. For a record that cannot be read, nothing was renumbered or dropped:
read it with the Kait version that wrote it, or restore the store's data from a backup. A version older than the one
that wrote it refuses a kind or field added since, even when the record's format is the same. See
[durable steps](https://ryvn-dev.github.io/kait/durable-steps/index.md#what-happened-to-this-run).

### KAIT-E229

`pinnedMcpTools` refused the import and built no tool: a pin or the `pins` map is malformed, `readOnly` names a tool
without a pin, or the server lacks a pinned tool, offers it twice, or describes it with other text than the pinned one
(`KaitConfigurationException`, kait-mcp, experimental).

**What to do:** Read the description the server sends now, as you would review a code change: it goes to the model. If
you accept it, compute the new pin as [MCP tools](https://ryvn-dev.github.io/kait/guide/tools/index.md#pin-the-descriptions-you-reviewed) shows; otherwise
leave the tool out of `pins`.

### KAIT-E230

`ReadOnlyDatabase.sqlite` could not open the file as a database that cannot be written, and no SQL ran: the driver is
missing, there is no such file, it is not a SQLite database, its path holds a `?`, or a trial write or a trial
`ATTACH` was not refused (`KaitConfigurationException`, kait-tools-sql, experimental).

**What to do:** Do what the message names; the cause in your log has SQLite's own answer. Add `org.xerial:sqlite-jdbc`
when the driver is missing. When a user has no database yet, throw a `ToolException` that says so from the `sqlTools`
block instead ([SQL tools](https://ryvn-dev.github.io/kait/guide/sql-tools/index.md)).

### KAIT-E231

`SheetFile` given a path that names no file it can read, or `importTo` a path outside an existing directory or with a
`?`, or no SQLite driver on the class path; nothing read or written (`KaitConfigurationException`, kait-tools-sheets,
experimental).

**What to do:** Store the upload before you open it, create the database's directory, and add `org.xerial:sqlite-jdbc`
to the application. In a `sheetTools` call it ends the run.

### KAIT-E232

An uploaded file that `SheetFile` cannot read, so nothing was read or imported: another format (`.xls`, `.xlsb`,
`.ods`), a password, damage, a document type in its XML, or a text that is not UTF-8 (`KaitConfigurationException`,
kait-tools-sheets, experimental).

**What to do:** Show the message to the user: it says how to save the file and names no path. In a `sheetTools` call
the model reads it as an error result.

### KAIT-E233

An uploaded file over a limit of `SheetFile`: its size, what it unpacks to, its rows, columns, texts or parts, or the
time to read it; not read further, and an import wrote no database (`KaitConfigurationException`, kait-tools-sheets,
experimental).

**What to do:** Ask for a smaller file. When files of that size are expected, raise `maxBytes`, `maxUnpackedBytes` or
`maxRows` of `SheetFile.open`, or the `timeout` of the call; the other limits are fixed.

### KAIT-E234

`SheetFile.importTo` put no database in place, and what was at its path is unchanged: there was a file already,
another connection writes the old database, SQLite or the disk failed, or the upload changed meanwhile
(`KaitConfigurationException`, kait-tools-sheets, experimental).

**What to do:** Do what the message names; the cause has the answer of SQLite or the disk. Pass `replace = true` only
when the file at the path is an earlier import.

### KAIT-E235

`readPdf` got a PDF that is encrypted and does not open without a password; nothing of it read
(`KaitConfigurationException`, kait-rag-pdf, experimental).

**What to do:** Ask the user for a copy saved without a password.

### KAIT-E236

`readPdf` got a file that cannot be opened, is not a PDF, is cut off or is damaged, a broken cross-reference table
included, or was written to while it was read; no page returned, not even the readable ones
(`KaitConfigurationException`, kait-rag-pdf, experimental).

**What to do:** Store the upload before you read it, or upload the file again. If it still fails and a viewer opens
it, save it from there as a new PDF. The cause has what the file system or the parser found.

### KAIT-E237

`readPdf` stopped at one of its limits, which the message names: file size, pages, characters, unpacked data, the
table of a font or time, or while four earlier reads had not stopped yet; no page returned
(`KaitConfigurationException`, kait-rag-pdf, experimental).

**What to do:** Ask for a smaller file or a part of it. Raise the named parameter only for files you trust
([limits](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-rag-pdf/README.md#limits)).

### KAIT-E238

`readPdf` found no text on any page, as in a scan; nothing to index (`KaitConfigurationException`, kait-rag-pdf,
experimental).

**What to do:** Run text recognition (OCR) on the file and read its result. Single pages without text do not fail: see
`PdfDocument.pagesWithoutText`.

### KAIT-E239

`readChildren` refused the call before any branch ran, and nothing was stored: no branch, more than 16, a blank key, a
key that holds `/`, two branches with one key, an n of `Keep.first` or `Keep.atLeast` below 1 or above the number of
branches, or an answer type without a serializer or with an interface or open class in it
(`KaitConfigurationException`, kait-strategies, experimental).

**What to do:** Do what the message names. Give each branch its own key without a slash, ask more than 16 branches in
several calls with their own ids, and return one type from every branch that kotlinx.serialization can store: a
`String`, or a class marked `@Serializable` ([Ask several, keep n](https://ryvn-dev.github.io/kait/guide/ask-several/index.md)).

### KAIT-E240

`CodeSandbox.docker` could not ask the Docker daemon, and no program ran: the `docker` command is missing, or the
daemon did not answer or answered something Kait cannot read (`KaitConfigurationException`, kait-tools-code,
experimental).

**What to do:** Run the command the message names in a shell on the same machine. Install Docker or put `docker` on
the `PATH` of this process, start the daemon, and let the process's user reach it ([code tools](https://ryvn-dev.github.io/kait/guide/code-tools/index.md)).

### KAIT-E241

`CodeSandbox.docker` found a daemon without a condition the module needs, which the message names, and no program ran:
it is not Linux, has no seccomp, cannot limit memory, swap, processes or processor time, has the cgroup driver `none`,
does not have the `runtime` asked for, or has no user namespace while `requireUserNamespace` is set
(`KaitConfigurationException`, kait-tools-code, experimental).

**What to do:** Fix the daemon or point `docker` at another one. Register the runtime with the daemon, or leave
`runtime` out; run the daemon rootless or with user namespaces, or decide that you accept one without and leave
`requireUserNamespace` at `false` ([what it isolates](https://ryvn-dev.github.io/kait/guide/code-tools/index.md#what-it-isolates-and-what-it-does-not)).

### KAIT-E242

The image given to `CodeSandbox.docker` is not present locally, or lacks `sh`, `tar`, `timeout` or `python3`; it was
not pulled, and no program ran (`KaitConfigurationException`, kait-tools-code, experimental).

**What to do:** Pull or build the image on the daemon's machine before the application starts, such as `docker pull
python:3.13-slim`; add the command the message names to your own image ([the image](https://ryvn-dev.github.io/kait/guide/code-tools/index.md#the-image)).

### KAIT-E243

A container kait-tools-code created is not what it asked for, or `docker create` printed a warning; the container was
removed without being started, and the run failed (`KaitConfigurationException`, kait-tools-code, experimental).

**What to do:** The message names the field or the warning. Something between Kait and the daemon changes containers
or cannot apply a limit: look at the daemon's configuration, its version and any plugin or proxy in front of it. Kait
has no setting that skips the check.

### KAIT-E244

The `results` directory of `CodeSandbox.docker` cannot be used, and no program ran: it cannot be created or written,
belongs to another user, or can be written by other users (`KaitConfigurationException`, kait-tools-code,
experimental).

**What to do:** Pass a `results` directory that belongs to the user of this process and that nobody else can write, or
let Kait create it.

### KAIT-E245

An execution store that does not list its runs by status or idempotency key (the default `listRuns`); no run was looked
for (`KaitConfigurationException`, experimental).

**What to do:** Use a store that implements `listRuns`, such as `InMemoryExecutionStore` or `JdbcExecutionStore`. For
your own store, keep the idempotency key of each step's intent where a query finds it, implement `listRuns`, and run
`ExecutionStoreContract` over it.

### KAIT-E246

An execution store that does not keep the configurations its runs used (the default `RunRecords.runConfigurations`);
nothing was read (`KaitConfigurationException`, experimental).

**What to do:** Use `InMemoryExecutionStore` or `JdbcExecutionStore`. For your own store, keep the document that
`appendRunEvent` gets in `refs.config` with the event, and return the documents in the order the run used them; a store
that wraps another forwards the call.

### KAIT-E247

An agent was to keep a file, its builder sets no `fileStore`, and its execution store is not a `FileStoreProvider`; the
file was not kept (`KaitConfigurationException`, experimental).

**What to do:** Add `fileStore = ...` to the agent's builder: a `JdbcFileStore`, or a `FileStore` of your own. Without
it an agent keeps files in the file store of its execution store, which `InMemoryExecutionStore` and
`JdbcExecutionStore` have. A store that wraps one of them forwards it with
`override val fileStore: FileStore get() = inner.fileStore`; see
[which file store an agent uses](https://ryvn-dev.github.io/kait/stores/index.md#which-file-store-an-agent-uses).

### KAIT-E248

A tool with a limit over every run (`limitTotal`) reached by a call that has no step to count it in: `invoke` or `stream`
(before any tool of the step runs), a run scope's tool port, `ManagedTool.call` or an unmanaged port; the tool did not
run; or such a tool given to kait-mcp's `kaitTools`, which then exports no tool (`KaitConfigurationException`,
experimental).

**What to do:** Run the turn with `start` and continue it with `resume`. In a run scope, call the tool with
`callAfterApproval`. See [a limit over every run](https://ryvn-dev.github.io/kait/production/index.md#a-limit-over-every-run).

### KAIT-E249

An execution store that does not count toward a limit over every run (the default `limitTotal` and `addToLimitTotal`);
nothing was counted, and the tool did not run or the model was not asked (`KaitConfigurationException`, experimental).

**What to do:** Use `InMemoryExecutionStore` or `JdbcExecutionStore`. A store that wraps one of them forwards both
functions; one written as `ExecutionStore by inner` forwards them once it is compiled against this version. A store of
your own holds the amounts as [Totals of limits](https://ryvn-dev.github.io/kait/stores/index.md#totals-of-limits) says; `ExecutionStoreContract` checks it.

### KAIT-E250

The `key` of a limit over every run returned a blank text, one over 512 characters or one with a NUL character, or two
limits of one tool returned the same key for a call; the tool did not run or the model was not asked
(`KaitConfigurationException`, experimental).

**What to do:** Return a text that names the total alone: what is counted, for whom and in which period, such as
`refund-cents/customer-7/2026-12-24`. Look for a context without the customer's id.

### KAIT-E251

An execution store that does not read the whole output of a cut tool result which the store it wraps keeps apart (the
default `stepOutput`); nothing was returned (`KaitConfigurationException`, experimental).

**What to do:** Forward `stepOutput` to the wrapped store, beside the other calls ([Wrapping a
store](https://ryvn-dev.github.io/kait/stores/index.md#wrapping-a-store)). A store that wraps with `ExecutionStore by inner` forwards it once it is compiled
against this version. Until then a run goes on: after a `resume` the model reads that the rest of a cut output is gone,
and Kait logs this code at WARN.

### KAIT-E252

An execution store that takes no requests to stop a run (it is no `RunStops`), given to `stopRun`, `runStop` or an agent's
`requestStop`; the run was not asked to stop (`KaitConfigurationException`, experimental).

**What to do:** Use `InMemoryExecutionStore` or `JdbcExecutionStore`. A store that wraps one of them declares `RunStops`
and forwards `requestStop` and `stopRequest` ([Wrapping a store](https://ryvn-dev.github.io/kait/stores/index.md#wrapping-a-store)). In a store of your own,
implement both as [stop requests](https://ryvn-dev.github.io/kait/stores/index.md#stop-requests) says; `ExecutionStoreContract` checks it.

### KAIT-E253

An execution store that keeps no note with a decision (the default `decideApproval` with a `note`); the approval was not
decided (`KaitConfigurationException`, experimental).

**What to do:** Decide without a note, or use `InMemoryExecutionStore` or `JdbcExecutionStore`. A store that wraps one of
them forwards `decideApproval(runId, approvalId, approved, decidedBy, note, arguments)`; one written as `ExecutionStore by
inner` forwards it once it is compiled against this version. In a store of your own, write the note in the change that
records the decision.

### KAIT-E254

`turnStep` called in the block of a `durableStep`; the turn did not run (`KaitConfigurationException`, experimental).

**What to do:** Call `turnStep` beside the durable step, in the same run scope: both are steps of the same run. The block
of a durable step runs once, and a turn may wait for a person and go on in a later entry.

### KAIT-E255

The turn of a turn step was continued or ended without its step: `resume` or `streamResume` with the turn's run id, or
`finishRun`, `reconcileCompleted` or `reconcileFailed` for a step whose turn the store still has; nothing ran and nothing
was changed (`KaitConfigurationException`, experimental).

**What to do:** Record decisions with `decide` and the turn's run id, then open the run scope of the plan again: its
`turnStep` goes on with the turn and records its answer ([Run a plan](https://ryvn-dev.github.io/kait/guide/run-a-plan/index.md)). To give the plan up, call
`stopRun` with the plan's run id. To reconcile a write inside the turn, name the turn's run and the write's step, as the
KAIT-E126 conflict does.

### KAIT-E256

The file given to `baseline` of `verifyWrites` is a baseline of a newer version than this kait-test reads, or is no
baseline; it was not compared and not written over (`KaitConfigurationException`, kait-test, experimental).

**What to do:** For a newer version, use the `kait-test` that wrote the file or a newer one. To go back to this one,
delete the file and write it again: run the test once with `KAIT_VERIFY_BASELINE=write`. For a file that is no baseline,
pass the path of the baseline ([Keep what was searched as a file](https://ryvn-dev.github.io/kait/guide/verify/index.md#keep-what-was-searched-as-a-file)).

### KAIT-E257

The connection given to `transactionStepIn` is in auto-commit mode, is read-only or leads to another database than the
store's, or the database of a `transactionStep` or `transactionStepIn` does not hold the store's tables; the block did
not run and nothing is stored (`KaitConfigurationException`, kait-store-jdbc, experimental).

**What to do:** Pass the connection your transaction is on: in Spring `DataSourceUtils.getConnection(dataSource)` in a
`@Transactional` method, with plain JDBC one with `autoCommit = false`. Or call `transactionStep`, which opens and
commits the transaction itself. The application's tables and those of the store belong in one database and schema: build
the store on the data source of that database and call `createSchema()` there at start-up
([a change in your own database](https://ryvn-dev.github.io/kait/guide/record-a-write/index.md#a-change-in-your-own-database)). From Java these are `stepIn` and
`step` of `TransactionSteps`, and `createSchemaBlocking()`.

### KAIT-E258

The file of promises of an application is of a newer version than this kait-test reads, holds an unfinished merge, has
two lines that disagree about one fact, or cannot be read as a file of promises; it was not compared and not written
over; or a kept history cannot be read or is of another search, or two tests keep files in one folder
(`KaitConfigurationException`, kait-test, experimental).

**What to do:** For a newer version, use the `kait-test` that wrote it or a newer one. After a merge, delete the marks,
keep both sides' lines, and of two that disagree the true one. Give each test a folder of its own. Otherwise restore the
file from git.

### KAIT-E259

Content that a JDBC store's `codec` could not encode or decode, or that was written with a codec the store does not
have or looks as if it was; the content was not stored, or nothing was returned (`KaitConfigurationException`, experimental).

**What to do:** The message names the table, the column and the row, and in most cases the codec. Pass the store, as `codec`, the
codec the row was written with, with every key it has used ([Encrypt stored text](https://ryvn-dev.github.io/kait/guide/encrypt-stored-text/index.md)). When
the codec and its keys are right, the row was changed or moved: restore it from a backup. When it could not encode,
read the cause and repair the codec; a write that had run by then has an unknown outcome (KAIT-E126).
A note, a cut output or a file that 0.3 stored before any process had a codec of the name in the message is plain and
only [looks encoded](https://ryvn-dev.github.io/kait/guide/encrypt-stored-text/index.md#content-that-looks-encoded): put `kait-codec::` before it in its
column, and it is read as it was written.

### KAIT-E260

The embedding store given to `LangChain4jDocumentIndex` refused a metadata filter or returned a segment outside it, so
no passage was returned; or it cannot remove by such a filter or add under given ids, and the write stopped
(`KaitConfigurationException`, kait-rag-langchain4j, experimental).

**What to do:** Use a store, or a configuration of it, that filters by metadata while it searches and compares values
whole and case-sensitively. The message names the store, and the cause has the store's own refusal. After a failed
`put`, call it again with a store that can do both ([what the store has to
do](https://github.com/ryvn-dev/kait/blob/v0.4.0-alpha.1/kait-rag-langchain4j/README.md#what-your-store-has-to-do)).

### KAIT-E261

The embedding store given to `LangChain4jDocumentIndex` holds segments that its `put` did not store, and either none of
its own or one among the hits whose metadata is missing or of another type; no passage was returned
(`KaitConfigurationException`, kait-rag-langchain4j, experimental).

**What to do:** Store the documents with `put`, which writes the metadata a search by scope needs. For a store that
something else fills, implement `PassageSearch` yourself ([your own index](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#your-own-index)). Let
nothing else write metadata that starts with `kait_`.

### KAIT-E262

A `ToolMatcher` given to `toolSearchMiddleware` returned a tool that is not one of those it was given, so the search
failed and found nothing; the model read an error result, and this is its cause (`KaitConfigurationException`,
experimental).

**What to do:** Return only tools from the list that `match` gets, the same objects, best first; do not keep tools of
another agent or build new ones. The message names the tool. When nothing fits, return an empty list
([Match by meaning](https://ryvn-dev.github.io/kait/guide/tool-search/index.md#match-by-meaning)).

### KAIT-E265

`toolFile` was called outside a tool handler of an agent's run, so there is no run to keep the file under, or
`messageFile` outside a model call of one, so there is no file store to read from; nothing was kept or sent
(`KaitConfigurationException`, experimental).

**What to do:** Call `toolFile` in the handler of a `readTool` or `writeTool` that the agent runs, on the handler's own
coroutine or one started in it, and return the part with `ToolContent(text).withParts(listOf(part))`. Code that runs
elsewhere, such as a thread pool of your own or a test that calls the handler's function directly, hands the bytes to
the handler first; see [Files](https://ryvn-dev.github.io/kait/guide/files/index.md). A provider module calls `messageFile` in `ChatModel.complete`, or in the
flow of `ChatModel.stream`, of a model that an agent asks; do not call the `ChatModel` yourself with a message that has
a file.

### KAIT-E280

`searchTools`, `searchToolsPrompt` or `searchToolsContract` was given an ability in `abilities` that the index does not
have, so no tool was registered (`KaitConfigurationException`, kait-rag, experimental).

**What to do:** Pass a part of `search.abilities`, or leave `abilities` out for every tool the index has. The message
names the ability and the index and lists what the index has
([Give the model fewer tools](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#give-the-model-fewer-tools)).

### KAIT-E290

An `Idempotency-Key` sent again with another request, to `kaitTurns` routes that have `idempotencyKeys`: another
message, `conversationId` or run id; answered 422 `idempotency_key_reused`, nothing run (kait-ktor, experimental; no
exception carries it).

**What to do:** In the client, make a new random key, such as a UUID, for each new request, and send the same key only
with the same request. To get the first answer, send the first request again as it was
([A start request sent again](https://ryvn-dev.github.io/kait/ktor-errors/index.md#a-start-request-sent-again)).

## The model provider (KAIT-E3xx)

### KAIT-E301

Provider failure (`ProviderException`).

**What to do:** Read `statusCode` and the message. 401 or 403: check the key and what it may call; a turn from `start`
keeps its state, so `resume` it with the fixed key. 400: check the model name, the parameters, the length of the
conversation and the schemas. 404: check `baseUrl`, the model name and `api`. 408, 409, 5xx and network failures are
retried up to `maxRetries` before you see them: go on later; a reply in another format is not. The message and
`requestId` (experimental) name the provider's request id when it sent one: quote it to the provider's support. A 429
for an exhausted quota is not retried: add credit first. With `summarizationMiddleware`, a summary that is empty or
was cut short (finish reason `Length` or `ContentFilter`) also fails the run with this code, and the stored history is
unchanged: raise the summary model's output limit, lower `maxSummaryInputTokens`, or pass another model.

### KAIT-E302

Provider rate limit (`RateLimitException`).

**What to do:** Kait retries it with backoff up to `maxRetries`, waiting `retryAfter` when the provider gave one. If
you still see it, send fewer requests or raise your provider limits.
