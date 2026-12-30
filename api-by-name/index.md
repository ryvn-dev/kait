# API by name

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

The names you import, and what you can write inside `createAgent { }` and `tools { }`, from A to Z. Each one leads to the page that explains it and to its entry in the [API reference](https://ryvn-dev.github.io/kait/api/), which has every member and parameter.

[A](#add) · [B](#budgetexceededexception) · [C](#canonicalargumentshash) · [D](#decide) · [E](#effectscenario) · [F](#failurerules) · [G](#genaimetricnames) · [H](#hostprocess) · [I](#indexeddocument) · [J](#jdbcconversationstore) · [K](#kait) · [L](#langchain4jdocumentindex) · [M](#managedtool) · [N](#nexttoolcall) · [O](#oldtoolresultsmiddleware) · [P](#passage) · [R](#ratelimitexception) · [S](#savedfile) · [T](#temperature) · [U](#unknowncontentpart) · [V](#verifyeffects) · [W](#withbudget)

## add

Function in `kait-api`, inside `tools { }`. Adds a previously built tool; a name already registered throws KaitConfigurationException [KAIT-E216](https://ryvn-dev.github.io/kait/errors/index.md#kait-e216).

Reference: [`add` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tools-builder/add.html).

## addAll

Function in `kait-api`, experimental, inside `tools { }`. Adds previously built tools, for example imported external tools.

Explained in [Many tools](https://ryvn-dev.github.io/kait/guide/tool-search/index.md). Reference: [`addAll` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tools-builder/add-all.html).

## Agent

Class in `kait-api`, `import dev.ryvn.kait.Agent`. A shareable agent with typed per-run context C; safe for concurrent invokes.

Explained in [Memory and per-request context: Typed per-request context](https://ryvn-dev.github.io/kait/guide/memory/index.md#typed-per-request-context). Reference: [`Agent` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent/index.html).

## AgentCalls

Interface in `kait-api`, experimental, `import dev.ryvn.kait.AgentCalls`. Experimental, for agent runtimes.

Reference: [`AgentCalls` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-calls/index.html).

## AgentEvent

Interface in `kait-api`, `import dev.ryvn.kait.AgentEvent`. What `agent.stream` emits while a run goes.

Explained in [Streaming: Stream tokens and tool events](https://ryvn-dev.github.io/kait/guide/streaming/index.md#stream-tokens-and-tool-events). Reference: [`AgentEvent` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-event/index.html).

## AgentEventStamper

Class in `kait-api`, experimental, `import dev.ryvn.kait.AgentEventStamper`. Experimental, for runtime authors.

Reference: [`AgentEventStamper` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-event-stamper/index.html).

## AgentListener

Interface in `kait-middleware`, `import dev.ryvn.kait.middleware.AgentListener`. Observes a run via listenerMiddleware; every callback defaults to a no-op and receives the run context.

Explained in [Limits, retries and middleware: Production middleware](https://ryvn-dev.github.io/kait/production/index.md#production-middleware). Reference: [`AgentListener` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/-agent-listener/index.html).

## AgentMiddleware

Interface in `kait-api`, `import dev.ryvn.kait.AgentMiddleware`. Hooks run before\* in registration order, after\* in reverse, wrap\* outermost-first.

Explained in [Limits, retries and middleware: Advanced: middleware hooks](https://ryvn-dev.github.io/kait/production/index.md#advanced-middleware-hooks). Reference: [`AgentMiddleware` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-middleware/index.html).

## AgentResult

Class in `kait-api`, `import dev.ryvn.kait.AgentResult`. Final result of a completed run.

Explained in [Files: Reading a file](https://ryvn-dev.github.io/kait/guide/files/index.md#reading-a-file). Reference: [`AgentResult` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-result/index.html).

## AgentRuntime

Interface in `kait-api`, experimental, `import dev.ryvn.kait.AgentRuntime`. Builds agents from an AgentSpec; `runtime.createAgent { }` builds one on it.

Reference: [`AgentRuntime` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-runtime/index.html).

## AgentSpec

Class in `kait-api`, experimental, `import dev.ryvn.kait.AgentSpec`. Everything a runtime needs to build an agent, as collected by AgentBuilder.

Reference: [`AgentSpec` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-spec/index.html).

## AgentState

Class in `kait-api`, `import dev.ryvn.kait.AgentState`. Immutable run state passed through middleware hooks; a hook returns a changed state built with the `with` functions.

Explained in [Limits, retries and middleware: Advanced: middleware hooks](https://ryvn-dev.github.io/kait/production/index.md#advanced-middleware-hooks). Reference: [`AgentState` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-state/index.html).

## anonymousRunIdFor

Function in `kait-ktor`, experimental, `import dev.ryvn.kait.ktor.anonymousRunIdFor`. The registry run id the run routes use for runId of a request with no principal, which they accept only when the plugin's `allowAnonymous` is true.

Reference: [`anonymousRunIdFor` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/anonymous-run-id-for.html).

## AnswerRejectedException

Class in `kait-api`, `import dev.ryvn.kait.AnswerRejectedException`. afterModel rejected the answer and reasks ran out ([KAIT-E121](https://ryvn-dev.github.io/kait/errors/index.md#kait-e121)).

Explained in [Limits, retries and middleware: Advanced: middleware hooks](https://ryvn-dev.github.io/kait/production/index.md#advanced-middleware-hooks). Reference: [`AnswerRejectedException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-answer-rejected-exception/index.html).

## ApiKey

Class in `kait-openai`, `import dev.ryvn.kait.openai.ApiKey`. The key openAi and OpenAiChatModel send, a type of its own so that a key and a model name cannot change places.

Explained in [Models: OpenAI and compatible servers](https://ryvn-dev.github.io/kait/guide/models/index.md#openai-and-compatible-servers). Reference: [`ApiKey` in kait-openai](https://ryvn-dev.github.io/kait/api/kait-openai/dev.ryvn.kait.openai/-api-key/index.html).

## ApprovalBinding

Class in `kait-api`, experimental, `import dev.ryvn.kait.ApprovalBinding`. Exactly what an approval allows.

Explained in [Limits, retries and middleware: Advanced: middleware hooks](https://ryvn-dev.github.io/kait/production/index.md#advanced-middleware-hooks). Reference: [`ApprovalBinding` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-approval-binding/index.html).

## approvalByReference

Function in `kait-api`, experimental, `import dev.ryvn.kait.approvalByReference`. The approval reference names, the reference PendingApproval.reference carries, read from this agent's execution store; null for a reference the store did not issue or no longer keeps.

Explained in [Approval turns (experimental): Over HTTP with kait-ktor](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#over-http-with-kait-ktor). Reference: [`approvalByReference` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/approval-by-reference.html).

## ApprovalCall

Class in `kait-api`, experimental, `import dev.ryvn.kait.ApprovalCall`. What KaitRunScope.callAfterApproval did; a sealed result, so waiting cannot be mistaken for a tool result.

Explained in [Conversation and execution stores: Execution store](https://ryvn-dev.github.io/kait/stores/index.md#execution-store). Reference: [`ApprovalCall` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-approval-call/index.html).

## ApprovalDecision

Class in `kait-api`, experimental, `import dev.ryvn.kait.ApprovalDecision`. A person's decision on one approval, made with approve or reject and passed to Agent.resume, which records it in the execution store.

Explained in [Search the model's moves: The application](https://ryvn-dev.github.io/kait/guide/search-moves/index.md#the-application). Reference: [`ApprovalDecision` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-approval-decision/index.html).

## ApprovalRecord

Class in `kait-api`, experimental, `import dev.ryvn.kait.ApprovalRecord`. A stored approval.

Explained in [Conversation and execution stores: Execution store](https://ryvn-dev.github.io/kait/stores/index.md#execution-store). Reference: [`ApprovalRecord` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-approval-record/index.html).

## ApprovalState

Class in `kait-api`, experimental, `import dev.ryvn.kait.ApprovalState`. Decision state of an approval.

Reference: [`ApprovalState` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-approval-state/index.html).

## assertSameWriteKey

Function in `kait-test`, experimental, `import dev.ryvn.kait.test.assertSameWriteKey`. Checks that first and second, two requests for the same business write, get the same idempotency key from tool, so that the second is recognised as a repeat of the first.

Reference: [`assertSameWriteKey` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/assert-same-write-key.html).

## asUnmanagedPort

Function in `kait-api`, experimental, `import dev.ryvn.kait.asUnmanagedPort`. Plain Kotlin model port with no run; each call, and each collection of ModelPort.stream, sends the next step number, and temperature when the request sets none.

Explained in [Durable steps: What it guarantees](https://ryvn-dev.github.io/kait/durable-steps/index.md#what-it-guarantees). Reference: [`asUnmanagedPort` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/as-unmanaged-port.html).

## BudgetExceededException

Class in `kait-api`, `import dev.ryvn.kait.BudgetExceededException`. Thrown when a token or cost budget ceiling is reached ([KAIT-E111](https://ryvn-dev.github.io/kait/errors/index.md#kait-e111)).

Explained in [Put a cap on what a run may cost](https://ryvn-dev.github.io/kait/recipes/cap-the-cost-of-a-run/index.md). Reference: [`BudgetExceededException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-budget-exceeded-exception/index.html).

## budgetMiddleware

Function in `kait-core`, `import dev.ryvn.kait.core.budgetMiddleware`. Middleware enforcing a soft per-run token/cost ceiling.

Explained in [Put a cap on what a run may cost](https://ryvn-dev.github.io/kait/recipes/cap-the-cost-of-a-run/index.md). Reference: [`budgetMiddleware` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/budget-middleware.html).

## build

Function in `kait-api`, inside `tools { }`. Returns the registered tools as an immutable list.

Reference: [`build` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tools-builder/build.html).

## buildManaged

Function in `kait-api`, experimental, inside `tools { }`. Registered tools as gated callables for adapters.

Reference: [`buildManaged` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tools-builder/build-managed.html).

## canonicalArgumentsHash

Function in `kait-api`, experimental, `import dev.ryvn.kait.canonicalArgumentsHash`. Hash of tool arguments for ApprovalBinding.argumentsHash.

Explained in [Durable steps: Binding a step to its input](https://ryvn-dev.github.io/kait/durable-steps/index.md#binding-a-step-to-its-input). Reference: [`canonicalArgumentsHash` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/canonical-arguments-hash.html).

## ChatModel

Interface in `kait-api`, `import dev.ryvn.kait.ChatModel`. Provider interface.

Explained in [Models](https://ryvn-dev.github.io/kait/guide/models/index.md). Reference: [`ChatModel` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-chat-model/index.html).

## ChatRequest

Class in `kait-ktor`, `import dev.ryvn.kait.ktor.ChatRequest`. Request body for the chat routes; conversationId is namespaced under the authenticated principal.

Explained in [Ktor: Writing your own route](https://ryvn-dev.github.io/kait/guide/ktor/index.md#writing-your-own-route). Reference: [`ChatRequest` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/-chat-request/index.html).

## ChatResponse

Class in `kait-ktor`, `import dev.ryvn.kait.ktor.ChatResponse`. Response body for `POST` chat and the SSE `completed` event.

Reference: [`ChatResponse` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/-chat-response/index.html).

## ChatTokenEvent

Class in `kait-ktor`, `import dev.ryvn.kait.ktor.ChatTokenEvent`. Payload of the SSE `token` event.

Reference: [`ChatTokenEvent` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/-chat-token-event/index.html).

## ChatToolFinishedEvent

Class in `kait-ktor`, `import dev.ryvn.kait.ktor.ChatToolFinishedEvent`. Payload of the SSE `tool_finished` event.

Reference: [`ChatToolFinishedEvent` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/-chat-tool-finished-event/index.html).

## ChatToolStartedEvent

Class in `kait-ktor`, `import dev.ryvn.kait.ktor.ChatToolStartedEvent`. Payload of the SSE `tool_started` event.

Reference: [`ChatToolStartedEvent` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/-chat-tool-started-event/index.html).

## Checkpointer

Interface in `kait-api`, `import dev.ryvn.kait.Checkpointer`. Stores conversation history by conversationId between runs.

Explained in [Memory and per-request context: Conversation memory](https://ryvn-dev.github.io/kait/guide/memory/index.md#conversation-memory). Reference: [`Checkpointer` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-checkpointer/index.html).

## checkpointer

Property in `kait-api`, inside `createAgent { }`. Conversation history store keyed by conversationId; null (default) keeps no history, and a call that passes a conversationId then fails with [KAIT-E210](https://ryvn-dev.github.io/kait/errors/index.md#kait-e210).

Explained in [Memory and per-request context: Conversation memory](https://ryvn-dev.github.io/kait/guide/memory/index.md#conversation-memory). Reference: [`checkpointer` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/checkpointer.html).

## CheckpointException

Class in `kait-api`, `import dev.ryvn.kait.CheckpointException`. Saving conversation history failed ([KAIT-E106](https://ryvn-dev.github.io/kait/errors/index.md#kait-e106)); the answer is on result.

Explained in [Memory and per-request context: Concurrent calls on one conversation](https://ryvn-dev.github.io/kait/guide/memory/index.md#concurrent-calls-on-one-conversation). Reference: [`CheckpointException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-checkpoint-exception/index.html).

## CheckpointVersioning

Interface in `kait-api`, `import dev.ryvn.kait.CheckpointVersioning`. How a Checkpointer saves a turn that another writer changed since the run loaded it.

Explained in [Memory and per-request context: Concurrent calls on one conversation](https://ryvn-dev.github.io/kait/guide/memory/index.md#concurrent-calls-on-one-conversation). Reference: [`CheckpointVersioning` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-checkpoint-versioning/index.html).

## checkPromises

Function in `kait-test`, experimental, `import dev.ryvn.kait.test.checkPromises`. Compares what agents promise with the file `promises.txt` in dir, without a search.

Explained in [Search for a history that writes twice: Keep what was searched as a file](https://ryvn-dev.github.io/kait/guide/verify/index.md#keep-what-was-searched-as-a-file). Reference: [`checkPromises` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/check-promises.html).

## childAgent

Function in `kait-core`, experimental, `import dev.ryvn.kait.core.childAgent`. Lets this agent's model hand a task to agent under the tool name, described to the model by description.

Explained in [Delegating to another agent](https://ryvn-dev.github.io/kait/guide/delegation/index.md). Reference: [`childAgent` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/child-agent.html).

## chunkPassages

Function in `kait-rag`, experimental, `import dev.ryvn.kait.rag.chunkPassages`. Splits a document into passages to index, each of at most maxChars characters and never across two parts.

Explained in [Answers from your documents: Splitting, replacing and deleting](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#splitting-replacing-and-deleting). Reference: [`chunkPassages` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/chunk-passages.html).

## Citation

Class in `kait-rag`, experimental, `import dev.ryvn.kait.rag.Citation`. A passage that the answer claims to rest on, as the model wrote it.

Explained in [Answers from your documents: Chat with a PDF](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#chat-with-a-pdf). Reference: [`Citation` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/-citation/index.html).

## citationsWithoutSource

Function in `kait-rag`, experimental, `import dev.ryvn.kait.rag.citationsWithoutSource`. The citations whose passage id and locator are not those of any of sources; empty when every citation names a source.

Explained in [Answers from your documents: Chat with a PDF](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#chat-with-a-pdf). Reference: [`citationsWithoutSource` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/citations-without-source.html).

## cleanupTimeout

Property in `kait-api`, inside `createAgent { }`. Bound on afterAgent cleanup hooks; default 10 seconds, null disables it.

Explained in [Go to production: Defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults). Reference: [`cleanupTimeout` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/cleanup-timeout.html).

## CleanupTimeoutException

Class in `kait-api`, `import dev.ryvn.kait.CleanupTimeoutException`. afterAgent cleanup exceeded its bound ([KAIT-E107](https://ryvn-dev.github.io/kait/errors/index.md#kait-e107)).

Explained in [Limits, retries and middleware: Advanced: middleware hooks](https://ryvn-dev.github.io/kait/production/index.md#advanced-middleware-hooks). Reference: [`CleanupTimeoutException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-cleanup-timeout-exception/index.html).

## clock

Property in `kait-api`, experimental, inside `createAgent { }`. Not read.

Explained in [Testing](https://ryvn-dev.github.io/kait/guide/testing/index.md). Reference: [`clock` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/clock.html).

## CodeFile

Class in `kait-tools-code`, experimental, `import dev.ryvn.kait.tools.code.CodeFile`. A file a program wrote to `/work/out`.

Explained in [Code tools: Files in and out](https://ryvn-dev.github.io/kait/guide/code-tools/index.md#files-in-and-out). Reference: [`CodeFile` in kait-tools-code](https://ryvn-dev.github.io/kait/api/kait-tools-code/dev.ryvn.kait.tools.code/-code-file/index.html).

## CodeSandbox

Class in `kait-tools-code`, experimental, `import dev.ryvn.kait.tools.code.CodeSandbox`. Where codeTools runs the programs the model writes, opened with docker.

Explained in [Code tools](https://ryvn-dev.github.io/kait/guide/code-tools/index.md). Reference: [`CodeSandbox` in kait-tools-code](https://ryvn-dev.github.io/kait/api/kait-tools-code/dev.ryvn.kait.tools.code/-code-sandbox/index.html).

## codeTools

Function in `kait-tools-code`, experimental, `import dev.ryvn.kait.tools.code.codeTools`. Gives the model one read tool, `run_python`, that runs a whole Python program in sandbox and returns its exit code, what it printed and the names of the files it wrote.

Explained in [Code tools](https://ryvn-dev.github.io/kait/guide/code-tools/index.md). Reference: [`codeTools` in kait-tools-code](https://ryvn-dev.github.io/kait/api/kait-tools-code/dev.ryvn.kait.tools.code/code-tools.html).

## codeToolsContract

Function in `kait-tools-code`, experimental, `import dev.ryvn.kait.tools.code.codeToolsContract`. What codeTools guarantees and what it does not; pass the name the tool was registered with.

Explained in [Code tools: What the model gets](https://ryvn-dev.github.io/kait/guide/code-tools/index.md#what-the-model-gets). Reference: [`codeToolsContract` in kait-tools-code](https://ryvn-dev.github.io/kait/api/kait-tools-code/dev.ryvn.kait.tools.code/code-tools-contract.html).

## ContentPart

Interface in `kait-api`, `import dev.ryvn.kait.ContentPart`. One extensible piece of message content beyond plain text, identified by a stable type string and carried as a JSON payload.

Explained in [Approval turns (experimental): What is stored](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#what-is-stored). Reference: [`ContentPart` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-content-part/index.html).

## contentPartFromJson

Function in `kait-api`, experimental, `import dev.ryvn.kait.contentPartFromJson`. Decodes a `{type, payload}` envelope.

Reference: [`contentPartFromJson` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/content-part-from-json.html).

## ContentPartSerializer

Object in `kait-api`, `import dev.ryvn.kait.ContentPartSerializer`. Serializer for ContentPart envelopes, used by `@Serializable` messages; unknown types decode as UnknownContentPart.

Reference: [`ContentPartSerializer` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-content-part-serializer/index.html).

## conversationIdFor

Function in `kait-ktor`, experimental, `import dev.ryvn.kait.ktor.conversationIdFor`. Namespaces a client conversationId under an authenticated principalId, as the built-in routes do without the plugin's `tenantOf`.

Explained in [Ktor: Writing your own route](https://ryvn-dev.github.io/kait/guide/ktor/index.md#writing-your-own-route). Reference: [`conversationIdFor` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/conversation-id-for.html).

## ConversationStore

Interface in `kait-api`, experimental, `import dev.ryvn.kait.ConversationStore`. Versioned conversation history.

Reference: [`ConversationStore` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-conversation-store/index.html).

## ConversationStoreCheckpointer

Class in `kait-core`, experimental, `import dev.ryvn.kait.core.ConversationStoreCheckpointer`. Checkpointer over a ConversationStore so today's agent gets compare-and-set saves.

Explained in [Conversation and execution stores: Use it with an agent](https://ryvn-dev.github.io/kait/stores/index.md#use-it-with-an-agent). Reference: [`ConversationStoreCheckpointer` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-conversation-store-checkpointer/index.html).

## ConversationVersionConflictException

Class in `kait-api`, `import dev.ryvn.kait.ConversationVersionConflictException`. Compare-and-set save rejected because the store holds actualVersion, not expectedVersion ([KAIT-E124](https://ryvn-dev.github.io/kait/errors/index.md#kait-e124)); nothing was saved and Kait never re-runs the turn.

Explained in [Memory and per-request context: Concurrent calls on one conversation](https://ryvn-dev.github.io/kait/guide/memory/index.md#concurrent-calls-on-one-conversation). Reference: [`ConversationVersionConflictException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-conversation-version-conflict-exception/index.html).

## CountingSystem

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.CountingSystem`. Stand-in for the outside system a write tool talks to, such as a payment or booking service.

Explained in [Search the model's moves](https://ryvn-dev.github.io/kait/guide/search-moves/index.md). Reference: [`CountingSystem` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-counting-system/index.html).

## CrashTest

Object in `kait-test`, experimental, `import dev.ryvn.kait.test.CrashTest`. Runs a scenario again and again, crashing it at another point each time, and restarts it.

Explained in [Search for a history that writes twice: The test](https://ryvn-dev.github.io/kait/guide/verify/index.md#the-test). Reference: [`CrashTest` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-crash-test/index.html).

## createAgent

Function in `kait-core`, `import dev.ryvn.kait.core.createAgent`. Creates a SimpleAgent, with no typed context, on the built-in KaitRuntime from the builder block; a model is required ([KAIT-E216](https://ryvn-dev.github.io/kait/errors/index.md#kait-e216)).

Function in `kait-api`, experimental, `import dev.ryvn.kait.createAgent`. Builds an agent on this runtime from the builder block, with no typed context; a model is required.

Explained in [Quickstart: Your first agent](https://ryvn-dev.github.io/kait/quickstart/index.md#your-first-agent). Reference: [`createAgent` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/create-agent.html), [`createAgent` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/create-agent.html).

## CursorRefusedException

Class in `kait-rag`, experimental, `import dev.ryvn.kait.rag.CursorRefusedException`. A PassageSearch refused a cursor.

Reference: [`CursorRefusedException` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/-cursor-refused-exception/index.html).

## decide

Function in `kait-api`, experimental, `import dev.ryvn.kait.decide`. Records decisions for the paused turn runId of owner as `resume` does, with the same checks, and returns the approvals it still waits for, as pendingApprovals does; it runs nothing and does not continue the turn.

Explained in [Run a plan: A person decides](https://ryvn-dev.github.io/kait/guide/run-a-plan/index.md#a-person-decides). Reference: [`decide` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/decide.html).

## decideAsApprover

Function in `kait-api`, experimental, `import dev.ryvn.kait.decideAsApprover`. Records decisions for the paused turn runId as decide does, for a person who is not the turn's owner.

Explained in [Approval turns (experimental): What is enforced where](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#what-is-enforced-where). Reference: [`decideAsApprover` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/decide-as-approver.html).

## decodeAgentEvent

Function in `kait-api`, experimental, `import dev.ryvn.kait.decodeAgentEvent`. Decodes an event envelope written by encodeAgentEvent.

Explained in [Streamed events: The envelope](https://ryvn-dev.github.io/kait/events/index.md#the-envelope). Reference: [`decodeAgentEvent` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/decode-agent-event.html).

## deleteUnnamedFiles

Function in `kait-core`, experimental, `import dev.ryvn.kait.core.deleteUnnamedFiles`. Deletes the files in fileStore that no run in executionStore names any more, among those saved before savedBefore, and returns how many it deleted, at most limit in one call.

Explained in [Files: How long a file is kept](https://ryvn-dev.github.io/kait/guide/files/index.md#how-long-a-file-is-kept). Reference: [`deleteUnnamedFiles` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/delete-unnamed-files.html).

## Description

Class in `kait-api`, experimental, `import dev.ryvn.kait.Description`. Says what a property of a `@Serializable` class means.

Explained in [Structured output: Say what a field means](https://ryvn-dev.github.io/kait/guide/structured-output/index.md#say-what-a-field-means). Reference: [`Description` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-description/index.html).

## DocumentPage

Class in `kait-rag`, experimental, `import dev.ryvn.kait.rag.DocumentPage`. One page of PassageSearch.listDocuments.

Reference: [`DocumentPage` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/-document-page/index.html).

## DocumentPart

Class in `kait-rag`, experimental, `import dev.ryvn.kait.rag.DocumentPart`. A part of a document with one place a reader can look up, such as a page.

Explained in [Answer from your own documents, with sources](https://ryvn-dev.github.io/kait/recipes/answers-from-your-documents/index.md). Reference: [`DocumentPart` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/-document-part/index.html).

## DurableStepFailedException

Class in `kait-api`, experimental, `import dev.ryvn.kait.DurableStepFailedException`. A durable step has a recorded failure in the execution store ([KAIT-E127](https://ryvn-dev.github.io/kait/errors/index.md#kait-e127)), so it is not run again.

Explained in [Durable steps: What it guarantees](https://ryvn-dev.github.io/kait/durable-steps/index.md#what-it-guarantees). Reference: [`DurableStepFailedException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-durable-step-failed-exception/index.html).

## EffectScenario

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.EffectScenario`. The scenario of verifyEffects.

Reference: [`EffectScenario` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-effect-scenario/index.html).

## encodeAgentEvent

Function in `kait-api`, experimental, `import dev.ryvn.kait.encodeAgentEvent`. Encodes event as a schema version 2 envelope JSON object.

Explained in [Streamed events: The envelope](https://ryvn-dev.github.io/kait/events/index.md#the-envelope). Reference: [`encodeAgentEvent` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/encode-agent-event.html).

## ExecutionConflictException

Class in `kait-api`, experimental, `import dev.ryvn.kait.ExecutionConflictException`. An ExecutionStore change was refused for reason and nothing was written ([KAIT-E126](https://ryvn-dev.github.io/kait/errors/index.md#kait-e126)); reload the run before deciding again.

Explained in [Run a plan: After a restart or a timeout: a write that may have run](https://ryvn-dev.github.io/kait/guide/run-a-plan/index.md#after-a-restart-or-a-timeout-a-write-that-may-have-run). Reference: [`ExecutionConflictException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-execution-conflict-exception/index.html).

## ExecutionConflictReason

Class in `kait-api`, experimental, `import dev.ryvn.kait.ExecutionConflictReason`. Why an ExecutionStore change was refused.

Explained in [Search for a history that writes twice: A recovery that passes](https://ryvn-dev.github.io/kait/guide/verify/index.md#a-recovery-that-passes). Reference: [`ExecutionConflictReason` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-execution-conflict-reason/index.html).

## ExecutionGuarantees

Class in `kait-api`, experimental, `import dev.ryvn.kait.ExecutionGuarantees`. What a port says it enforces on each call, one flag per check; a plain class.

Reference: [`ExecutionGuarantees` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-execution-guarantees/index.html).

## ExecutionStore

Interface in `kait-api`, experimental, `import dev.ryvn.kait.ExecutionStore`. Durable record of a run, so a new process can resume it without re-running completed steps and without re-running a write whose outcome is unknown.

Explained in [Conversation and execution stores: Execution store](https://ryvn-dev.github.io/kait/stores/index.md#execution-store). Reference: [`ExecutionStore` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-execution-store/index.html).

## executionStore

Property in `kait-api`, experimental, inside `createAgent { }`. Where Agent.start and Agent.resume keep a turn that pauses for a person, its approvals and the record of each write it runs, and the totals of limits over every run; null by default.

Explained in [Conversation and execution stores: Execution store](https://ryvn-dev.github.io/kait/stores/index.md#execution-store). Reference: [`executionStore` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/execution-store.html).

## ExecutionStoreContract

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.ExecutionStoreContract`. JUnit 5 contract every ExecutionStore must pass; extend it, implement createStore, and declare JUnit Jupiter (API and engine) for your tests.

Explained in [Conversation and execution stores: Execution store](https://ryvn-dev.github.io/kait/stores/index.md#execution-store). Reference: [`ExecutionStoreContract` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-execution-store-contract/index.html).

## ExperimentalKaitApi

Class in `kait-api`, `import dev.ryvn.kait.ExperimentalKaitApi`. Marks API that may change before 1.0.

Explained in [Compatibility: Stable and experimental API](https://ryvn-dev.github.io/kait/compatibility/index.md#stable-and-experimental-api). Reference: [`ExperimentalKaitApi` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-experimental-kait-api/index.html).

## externalContentTool

Function in `kait-api`, experimental, inside `tools { }`. The externalTool with an `idempotencyKey` whose handler returns a ToolContent, so a tool taken from another system can hand back the call that reads on (ToolContent.next) and not only a text.

Reference: [`externalContentTool` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tools-builder/external-content-tool.html).

## externalTool

Function in `kait-api`, experimental, inside `tools { }`. Registers an external tool from a JSON parameters schema.

Reference: [`externalTool` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tools-builder/external-tool.html).

## FailureRules

Object in `kait-api`, experimental, `import dev.ryvn.kait.FailureRules`. Experimental runtime seam, not for applications.

Reference: [`FailureRules` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-failure-rules/index.html).

## FakeModel

Class in `kait-test`, `import dev.ryvn.kait.test.FakeModel`. Scripted ChatModel for offline tests; records every request in requests.

Explained in [Testing](https://ryvn-dev.github.io/kait/guide/testing/index.md). Reference: [`FakeModel` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-fake-model/index.html).

## FakeStep

Interface in `kait-test`, `import dev.ryvn.kait.test.FakeStep`. One scripted model outcome, consumed in order by FakeModel complete/stream calls.

Explained in [Test an agent without a network](https://ryvn-dev.github.io/kait/recipes/test-without-a-network/index.md). Reference: [`FakeStep` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-fake-step/index.html).

## FaultyStore

Function in `kait-test`, experimental, `import dev.ryvn.kait.test.FaultyStore`. Wraps store in a FaultyStore.

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.FaultyStore`. An ExecutionStore that keeps everything in the store it wraps and fails, or stops the process, where a test asks.

Reference: [`FaultyStore` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-faulty-store.html), [`FaultyStore` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-faulty-store/index.html).

## FileChange

Class in `kait-tools-files`, experimental, `import dev.ryvn.kait.tools.files.FileChange`. What a write tool of fileTools is about to do, for the check that allows or denies it.

Explained in [File tools: Let the model write](https://ryvn-dev.github.io/kait/guide/file-tools/index.md#let-the-model-write). Reference: [`FileChange` in kait-tools-files](https://ryvn-dev.github.io/kait/api/kait-tools-files/dev.ryvn.kait.tools.files/-file-change/index.html).

## FileContentPart

Class in `kait-api`, experimental, `import dev.ryvn.kait.FileContentPart`. A file a run made or was given, named by reference.

Explained in [Conversation and execution stores: File store](https://ryvn-dev.github.io/kait/stores/index.md#file-store). Reference: [`FileContentPart` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-file-content-part/index.html).

## fileMediaTypes

Property in `kait-api`, experimental, inside `createAgent { }`. The media types a message may come with and a tool may hand over, such as `setOf("image/png")`; null, the default, for any.

Explained in [Files: Limits](https://ryvn-dev.github.io/kait/guide/files/index.md#limits). Reference: [`fileMediaTypes` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/file-media-types.html).

## FileStore

Interface in `kait-api`, experimental, `import dev.ryvn.kait.FileStore`. Where the bytes of files live, each under the run that owns it and the hash of its bytes.

Explained in [Conversation and execution stores: File store](https://ryvn-dev.github.io/kait/stores/index.md#file-store). Reference: [`FileStore` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-file-store/index.html).

## fileStore

Property in `kait-api`, experimental, inside `createAgent { }`. Where the agent keeps the bytes of files; null by default, and then it follows executionStore.

Explained in [Files](https://ryvn-dev.github.io/kait/guide/files/index.md). Reference: [`fileStore` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/file-store.html).

## FileStoreContract

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.FileStoreContract`. JUnit 5 contract every FileStore must pass; extend it, implement createStore, and declare JUnit Jupiter (API and engine) for your tests.

Explained in [Conversation and execution stores: File store](https://ryvn-dev.github.io/kait/stores/index.md#file-store). Reference: [`FileStoreContract` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-file-store-contract/index.html).

## FileStoreProvider

Interface in `kait-api`, experimental, `import dev.ryvn.kait.FileStoreProvider`. An execution store that has a file store over the same storage.

Explained in [Conversation and execution stores: Execution store](https://ryvn-dev.github.io/kait/stores/index.md#execution-store). Reference: [`FileStoreProvider` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-file-store-provider/index.html).

## fileTools

Function in `kait-tools-files`, experimental, `import dev.ryvn.kait.tools.files.fileTools`. Gives the model tools over the text files of the folder that root returns for the run's context.

Explained in [File tools: Add it to an agent](https://ryvn-dev.github.io/kait/guide/file-tools/index.md#add-it-to-an-agent). Reference: [`fileTools` in kait-tools-files](https://ryvn-dev.github.io/kait/api/kait-tools-files/dev.ryvn.kait.tools.files/file-tools.html).

## fileToolsContract

Function in `kait-tools-files`, experimental, `import dev.ryvn.kait.tools.files.fileToolsContract`. What fileTools guarantees and what it does not.

Reference: [`fileToolsContract` in kait-tools-files](https://ryvn-dev.github.io/kait/api/kait-tools-files/dev.ryvn.kait.tools.files/file-tools-contract.html).

## fileWriteLanded

Function in `kait-tools-files`, experimental, `import dev.ryvn.kait.tools.files.fileWriteLanded`. Whether the file has what the write that declared key was to put there.

Explained in [File tools: When a write has no known end](https://ryvn-dev.github.io/kait/guide/file-tools/index.md#when-a-write-has-no-known-end). Reference: [`fileWriteLanded` in kait-tools-files](https://ryvn-dev.github.io/kait/api/kait-tools-files/dev.ryvn.kait.tools.files/file-write-landed.html).

## finishExpiredTurns

Function in `kait-core`, experimental, `import dev.ryvn.kait.core.finishExpiredTurns`. Finishes, at most limit per call, the turns paused for a person that nobody continued, and returns their run ids.

Explained in [Approval by a person (experimental): Turns nobody comes back to](https://ryvn-dev.github.io/kait/guide/approval/index.md#turns-nobody-comes-back-to). Reference: [`finishExpiredTurns` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/finish-expired-turns.html).

## FinishReason

Class in `kait-api`, `import dev.ryvn.kait.FinishReason`. Why a model response or run finished.

Explained in [Limits, retries and middleware: What a call returns](https://ryvn-dev.github.io/kait/production/index.md#what-a-call-returns). Reference: [`FinishReason` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-finish-reason/index.html).

## finishRun

Function in `kait-core`, experimental, `import dev.ryvn.kait.core.finishRun`. Marks run runId finished, so that ExecutionStore.listResumableRuns no longer lists it and nothing changes it again; the steps and approvals it recorded stay readable.

Explained in [Approval turns (experimental): What is stored](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#what-is-stored). Reference: [`finishRun` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/finish-run.html).

## GenAiMetricNames

Class in `kait-otel`, experimental, `import dev.ryvn.kait.otel.GenAiMetricNames`. The names openTelemetryMetrics records under.

Explained in [Tracing with OpenTelemetry: Metrics](https://ryvn-dev.github.io/kait/guide/tracing/index.md#metrics). Reference: [`GenAiMetricNames` in kait-otel](https://ryvn-dev.github.io/kait/api/kait-otel/dev.ryvn.kait.otel/-gen-ai-metric-names/index.html).

## GuardrailResult

Interface in `kait-middleware`, `import dev.ryvn.kait.middleware.GuardrailResult`. Verdict of a guardrail check.

Explained in [Limits, retries and middleware: Production middleware](https://ryvn-dev.github.io/kait/production/index.md#production-middleware). Reference: [`GuardrailResult` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/-guardrail-result/index.html).

## GuardrailStage

Class in `kait-api`, `import dev.ryvn.kait.GuardrailStage`. Whether a guardrail checks input or output.

Explained in [Limits, retries and middleware: Advanced: middleware hooks](https://ryvn-dev.github.io/kait/production/index.md#advanced-middleware-hooks). Reference: [`GuardrailStage` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-guardrail-stage/index.html).

## GuardrailTripwireException

Class in `kait-api`, `import dev.ryvn.kait.GuardrailTripwireException`. A guardrail tripped and stopped the run ([KAIT-E112](https://ryvn-dev.github.io/kait/errors/index.md#kait-e112)).

Explained in [Limits, retries and middleware: Production middleware](https://ryvn-dev.github.io/kait/production/index.md#production-middleware). Reference: [`GuardrailTripwireException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-guardrail-tripwire-exception/index.html).

## HostProcess

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.HostProcess`. One process of a service that a search stops and starts again.

Explained in [Search for a history that writes twice: Stop a service at each commit](https://ryvn-dev.github.io/kait/guide/verify/index.md#stop-a-service-at-each-commit). Reference: [`HostProcess` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-host-process/index.html).

## IndexedDocument

Class in `kait-rag`, experimental, `import dev.ryvn.kait.rag.IndexedDocument`. A document as PassageSearch.listDocuments lists it.

Reference: [`IndexedDocument` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/-indexed-document/index.html).

## InMemoryCheckpointer

Class in `kait-core`, `import dev.ryvn.kait.core.InMemoryCheckpointer`. Bounded in-memory Checkpointer; history is lost on process exit.

Explained in [Memory and per-request context: Conversation memory](https://ryvn-dev.github.io/kait/guide/memory/index.md#conversation-memory). Reference: [`InMemoryCheckpointer` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-in-memory-checkpointer/index.html).

## InMemoryConversationStore

Class in `kait-core`, experimental, `import dev.ryvn.kait.core.InMemoryConversationStore`. Bounded, thread-safe in-memory ConversationStore; history is lost on process exit and on eviction.

Explained in [Conversation and execution stores: Which store](https://ryvn-dev.github.io/kait/stores/index.md#which-store). Reference: [`InMemoryConversationStore` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-in-memory-conversation-store/index.html).

## InMemoryDocumentIndex

Class in `kait-rag`, experimental, `import dev.ryvn.kait.rag.InMemoryDocumentIndex`. A keyword index in memory, for tests, examples and small data in one process.

Explained in [Answer from your own documents, with sources](https://ryvn-dev.github.io/kait/recipes/answers-from-your-documents/index.md). Reference: [`InMemoryDocumentIndex` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/-in-memory-document-index/index.html).

## InMemoryExecutionStore

Class in `kait-core`, experimental, `import dev.ryvn.kait.core.InMemoryExecutionStore`. Bounded, thread-safe in-memory ExecutionStore for tests and single-process use; everything is lost on process exit.

Explained in [Conversation and execution stores: Execution store](https://ryvn-dev.github.io/kait/stores/index.md#execution-store). Reference: [`InMemoryExecutionStore` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-in-memory-execution-store/index.html).

## InMemoryFileStore

Class in `kait-core`, experimental, `import dev.ryvn.kait.core.InMemoryFileStore`. A FileStore in this process's memory, for tests and for an agent without an execution store.

Explained in [Conversation and execution stores: File store](https://ryvn-dev.github.io/kait/stores/index.md#file-store). Reference: [`InMemoryFileStore` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-in-memory-file-store/index.html).

## InputFile

Class in `kait-api`, experimental, `import dev.ryvn.kait.InputFile`. One file of a UserInput, made with of from a path, from bytes or from a function that opens a stream.

Explained in [Files: Sending files with a message](https://ryvn-dev.github.io/kait/guide/files/index.md#sending-files-with-a-message). Reference: [`InputFile` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-input-file/index.html).

## inputGuardrailMiddleware

Function in `kait-middleware`, `import dev.ryvn.kait.middleware.inputGuardrailMiddleware`. Checks the text of the latest user message with check before the run; content parts are not checked, so what a picture, PDF or sound file of the message says reaches the model unchecked.

Explained in [Files: Sending files with a message](https://ryvn-dev.github.io/kait/guide/files/index.md#sending-files-with-a-message). Reference: [`inputGuardrailMiddleware` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/input-guardrail-middleware.html).

## InterruptedWriteRecorder

Class in `kait-api`, experimental, `import dev.ryvn.kait.InterruptedWriteRecorder`. Receives the ToolCallOutcome.Unknown result of a write a ToolPort started and that was then cancelled, before the port rethrows the cancellation.

Reference: [`InterruptedWriteRecorder` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-interrupted-write-recorder/index.html).

## invoke

Function in `kait-api`, experimental, `import dev.ryvn.kait.invoke`. Agent.invoke for a message with files, such as a picture, a PDF or a recording; see UserInput.

Explained in [Tracing with OpenTelemetry: Metrics](https://ryvn-dev.github.io/kait/guide/tracing/index.md#metrics). Reference: [`invoke` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/invoke.html).

## invokeStructuredOutput

Function in `kait-api`, experimental, `import dev.ryvn.kait.invokeStructuredOutput`. Runs one turn whose final reply must pass output; returns the value with usage and run id.

Reference: [`invokeStructuredOutput` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/invoke-structured-output.html).

## JdbcConversationStore

Class in `kait-store-jdbc`, experimental, `import dev.ryvn.kait.store.jdbc.JdbcConversationStore`. ConversationStore in one SQL table, a high-water table (`<tableName>_hwm`) and a schema marker (`<tableName>_schema`) over plain JDBC.

Explained in [Encrypt stored text: A codec with AES-GCM](https://ryvn-dev.github.io/kait/guide/encrypt-stored-text/index.md#a-codec-with-aes-gcm). Reference: [`JdbcConversationStore` in kait-store-jdbc](https://ryvn-dev.github.io/kait/api/kait-store-jdbc/dev.ryvn.kait.store.jdbc/-jdbc-conversation-store/index.html).

## JdbcDialect

Class in `kait-store-jdbc`, experimental, `import dev.ryvn.kait.store.jdbc.JdbcDialect`. SQL dialect of a JdbcConversationStore; it selects the column types in JdbcConversationStore.schema.

Explained in [Encrypt stored text: A codec with AES-GCM](https://ryvn-dev.github.io/kait/guide/encrypt-stored-text/index.md#a-codec-with-aes-gcm). Reference: [`JdbcDialect` in kait-store-jdbc](https://ryvn-dev.github.io/kait/api/kait-store-jdbc/dev.ryvn.kait.store.jdbc/-jdbc-dialect/index.html).

## JdbcExecutionStore

Class in `kait-store-jdbc`, experimental, `import dev.ryvn.kait.store.jdbc.JdbcExecutionStore`. ExecutionStore in four SQL tables (`<prefix>runs`, `<prefix>steps`, `<prefix>approvals`, `<prefix>run_leases`), three run record tables, two tables that belong to no run (`<prefix>run_configs`, `<prefix>limit_totals`) and a schema marker (`<prefix>schema`) over plain JDBC.

Explained in [Conversation and execution stores: Execution store](https://ryvn-dev.github.io/kait/stores/index.md#execution-store). Reference: [`JdbcExecutionStore` in kait-store-jdbc](https://ryvn-dev.github.io/kait/api/kait-store-jdbc/dev.ryvn.kait.store.jdbc/-jdbc-execution-store/index.html).

## JdbcFileStore

Class in `kait-store-jdbc`, experimental, `import dev.ryvn.kait.store.jdbc.JdbcFileStore`. A FileStore in two tables over plain JDBC, `<prefix>files` with one row for each file and `<prefix>file_chunks` with its bytes in rows of 1 MiB, so no file is ever in memory whole.

Explained in [Conversation and execution stores: File store](https://ryvn-dev.github.io/kait/stores/index.md#file-store). Reference: [`JdbcFileStore` in kait-store-jdbc](https://ryvn-dev.github.io/kait/api/kait-store-jdbc/dev.ryvn.kait.store.jdbc/-jdbc-file-store/index.html).

## Kait

Property in `kait-ktor`, `import dev.ryvn.kait.ktor.Kait`. Ktor plugin holding the agent, principal resolver, and SSE settings for kaitAgent and kaitRuns routes; install throws KaitConfigurationException ([KAIT-E226](https://ryvn-dev.github.io/kait/errors/index.md#kait-e226)) when heartbeatInterval is non-positive or a request limit is below 1.

Explained in [Ktor: Run it locally first](https://ryvn-dev.github.io/kait/guide/ktor/index.md#run-it-locally-first). Reference: [`Kait` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/-kait.html).

## kaitAgent

Function in `kait-ktor`, `import dev.ryvn.kait.ktor.kaitAgent`. Serves the agent set in `install(Kait) { ... }` at `POST [path]`, which answers with one JSON body, and at `POST [path]/stream`, which sends server-sent events; path defaults to `/chat`.

Explained in [Ktor: Runs that are stored](https://ryvn-dev.github.io/kait/guide/ktor/index.md#runs-that-are-stored). Reference: [`kaitAgent` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/kait-agent.html).

## KaitConfig

Class in `kait-ktor`, `import dev.ryvn.kait.ktor.KaitConfig`. Configuration for `install(Kait) { ... }`, the block's receiver; values are captured at install, so configure it only inside the install block.

Reference: [`KaitConfig` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/-kait-config/index.html).

## KaitConfigurationException

Class in `kait-api`, `import dev.ryvn.kait.KaitConfigurationException`. Invalid configuration or API misuse (outcome `ConfigurationError`); code names the rule, and docs/errors.md has an entry for each with what to do.

Explained in [Code tools: What is refused](https://ryvn-dev.github.io/kait/guide/code-tools/index.md#what-is-refused). Reference: [`KaitConfigurationException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-kait-configuration-exception/index.html).

## KaitDsl

Class in `kait-api`, `import dev.ryvn.kait.KaitDsl`. DSL marker preventing implicit receiver leakage in Kait builders.

Reference: [`KaitDsl` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-kait-dsl/index.html).

## KaitError

Class in `kait-ktor`, `import dev.ryvn.kait.ktor.KaitError`. Structured error detail inside KaitErrorResponse.

Reference: [`KaitError` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/-kait-error/index.html).

## KaitErrorResponse

Class in `kait-ktor`, `import dev.ryvn.kait.ktor.KaitErrorResponse`. Structured error body.

Explained in [Ktor: Writing your own route](https://ryvn-dev.github.io/kait/guide/ktor/index.md#writing-your-own-route). Reference: [`KaitErrorResponse` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/-kait-error-response/index.html).

## KaitException

Class in `kait-api`, `import dev.ryvn.kait.KaitException`. Base of all Kait failures; message starts with the stable code.

Explained in [Ktor: Writing your own route](https://ryvn-dev.github.io/kait/guide/ktor/index.md#writing-your-own-route). Reference: [`KaitException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-kait-exception/index.html).

## kaitHttpError

Function in `kait-ktor`, experimental, `import dev.ryvn.kait.ktor.kaitHttpError`. Maps a run failure to the HTTP status and structured error body the built-in routes return, keyed by the exception's KAIT code; unknown failures become a generic 500 without internal detail.

Explained in [Ktor: Writing your own route](https://ryvn-dev.github.io/kait/guide/ktor/index.md#writing-your-own-route). Reference: [`kaitHttpError` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/kait-http-error.html).

## kaitMcpTimeouts

Function in `kait-mcp`, experimental, `import dev.ryvn.kait.mcp.kaitMcpTimeouts`. Raises the time limits of the HTTP client an MCP transport is built on, so that `callTimeout` is what ends a call.

Explained in [Tools: MCP tools (experimental)](https://ryvn-dev.github.io/kait/guide/tools/index.md#mcp-tools-experimental). Reference: [`kaitMcpTimeouts` in kait-mcp](https://ryvn-dev.github.io/kait/api/kait-mcp/dev.ryvn.kait.mcp/kait-mcp-timeouts.html).

## KaitRun

Class in `kait-api`, `import dev.ryvn.kait.KaitRun`. Per-run scope installed by the runtime; read it in middleware and tools via `currentCoroutineContext()[KaitRun]`.

Explained in [Tracing with OpenTelemetry: Metrics](https://ryvn-dev.github.io/kait/guide/tracing/index.md#metrics). Reference: [`KaitRun` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-kait-run/index.html).

## kaitRuns

Function in `kait-ktor`, experimental, `import dev.ryvn.kait.ktor.kaitRuns`. Registers `POST [path]/{runId}`, which starts the run once in runs (202; 200 when the same request attaches to it; 409 for a different one), and `GET [path]/{runId}/events`, which observes it as SSE from `Last-Event-ID` or `?from=` without running anything.

Explained in [Streamed events: Starting a run once and observing it](https://ryvn-dev.github.io/kait/events/index.md#starting-a-run-once-and-observing-it). Reference: [`kaitRuns` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/kait-runs.html).

## KaitRunScope

Class in `kait-api`, experimental, `import dev.ryvn.kait.KaitRunScope`. Experimental run scope.

Reference: [`KaitRunScope` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-kait-run-scope/index.html).

## KaitRuntime

Object in `kait-core`, experimental, `import dev.ryvn.kait.core.KaitRuntime`. The built-in runtime; adds retry middleware when `maxRetries > 0` and none is registered.

Reference: [`KaitRuntime` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-kait-runtime/index.html).

## kaitStructuredOutput

Function in `kait-ktor`, experimental, `import dev.ryvn.kait.ktor.kaitStructuredOutput`. Serves agent at `POST [path]`, which answers with one value of the type output describes, checked by its validator, in `{"value".

Explained in [Ktor: One typed value](https://ryvn-dev.github.io/kait/guide/ktor/index.md#one-typed-value). Reference: [`kaitStructuredOutput` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/kait-structured-output.html).

## KaitTimeoutException

Class in `kait-api`, `import dev.ryvn.kait.KaitTimeoutException`. Run or single model call timed out ([KAIT-E103](https://ryvn-dev.github.io/kait/errors/index.md#kait-e103)); perModelCall tells which.

Explained in [Limits, retries and middleware: Production middleware](https://ryvn-dev.github.io/kait/production/index.md#production-middleware). Reference: [`KaitTimeoutException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-kait-timeout-exception/index.html).

## kaitTools

Function in `kait-mcp`, experimental, `import dev.ryvn.kait.mcp.kaitTools`. Exports Kait tools defined with the usual ToolsBuilder DSL on this MCP Server, so external MCP clients can call them.

Explained in [Tools: MCP tools (experimental)](https://ryvn-dev.github.io/kait/guide/tools/index.md#mcp-tools-experimental). Reference: [`kaitTools` in kait-mcp](https://ryvn-dev.github.io/kait/api/kait-mcp/dev.ryvn.kait.mcp/kait-tools.html).

## kaitTurns

Function in `kait-ktor`, experimental, `import dev.ryvn.kait.ktor.kaitTurns`. Registers the routes of turns that can pause for a person, inside your authenticate block.

Explained in [Ktor: Runs that are stored](https://ryvn-dev.github.io/kait/guide/ktor/index.md#runs-that-are-stored). Reference: [`kaitTurns` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/kait-turns.html).

## Keep

Class in `kait-strategies`, experimental, `import dev.ryvn.kait.strategies.Keep`. Which answers readChildren keeps, and so when it returns.

Explained in [Ask several, keep n: Stored: readChildren](https://ryvn-dev.github.io/kait/guide/ask-several/index.md#stored-readchildren). Reference: [`Keep` in kait-strategies](https://ryvn-dev.github.io/kait/api/kait-strategies/dev.ryvn.kait.strategies/-keep/index.html).

## LangChain4jDocumentIndex

Class in `kait-rag-langchain4j`, experimental, `import dev.ryvn.kait.rag.langchain4j.LangChain4jDocumentIndex`. A document index in a LangChain4j embedding store, for `searchTools`.

Explained in [Answers from your documents: An index in a LangChain4j store](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#an-index-in-a-langchain4j-store). Reference: [`LangChain4jDocumentIndex` in kait-rag-langchain4j](https://ryvn-dev.github.io/kait/api/kait-rag-langchain4j/dev.ryvn.kait.rag.langchain4j/-lang-chain4j-document-index/index.html).

## LimitClaim

Class in `kait-api`, experimental, `import dev.ryvn.kait.LimitClaim`. What one call counts toward one limit of its tool.

Reference: [`LimitClaim` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-limit-claim/index.html).

## LimitExceededException

Class in `kait-api`, `import dev.ryvn.kait.LimitExceededException`. A configured call limit was exceeded ([KAIT-E102](https://ryvn-dev.github.io/kait/errors/index.md#kait-e102)).

Reference: [`LimitExceededException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-limit-exceeded-exception/index.html).

## LimitTotal

Class in `kait-api`, experimental, `import dev.ryvn.kait.LimitTotal`. A stored total.

Reference: [`LimitTotal` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-limit-total/index.html).

## limitTotal

Function in `kait-api`, experimental, inside `tools { }`. A limit on what a tool's calls come to over every run, in every process on one execution store, for `writeTool(..., limits = ...)`.

Explained in [Approval by a person (experimental): Ask when a limit is passed](https://ryvn-dev.github.io/kait/guide/approval/index.md#ask-when-a-limit-is-passed). Reference: [`limitTotal` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tools-builder/limit-total.html).

## ListenerFailureBehavior

Class in `kait-middleware`, `import dev.ryvn.kait.middleware.ListenerFailureBehavior`. What listenerMiddleware does when a listener callback throws.

Explained in [Limits, retries and middleware: Production middleware](https://ryvn-dev.github.io/kait/production/index.md#production-middleware). Reference: [`ListenerFailureBehavior` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/-listener-failure-behavior/index.html).

## listenerMiddleware

Function in `kait-middleware`, `import dev.ryvn.kait.middleware.listenerMiddleware`. Reports run, model-call, and tool-call events to listener; listener failures default to `Continue` and are reported to onListenerError.

Explained in [Limits, retries and middleware: Production middleware](https://ryvn-dev.github.io/kait/production/index.md#production-middleware). Reference: [`listenerMiddleware` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/listener-middleware.html).

## ManagedTool

Class in `kait-api`, experimental, `import dev.ryvn.kait.ManagedTool`. Experimental gated tool callable for external adapters (MCP, OpenAPI, AG-UI); adapters need no core internals.

Explained in [Approval turns (experimental): Declaring a tool that needs a person](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#declaring-a-tool-that-needs-a-person). Reference: [`ManagedTool` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-managed-tool/index.html).

## manifest

Function in `kait-api`, experimental, `import dev.ryvn.kait.manifest`. Returns the versioned agent manifest.

Explained in [Tools: Tools in a library (experimental)](https://ryvn-dev.github.io/kait/guide/tools/index.md#tools-in-a-library-experimental). Reference: [`manifest` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/manifest.html).

## manifestJson

Function in `kait-api`, experimental, `import dev.ryvn.kait.manifestJson`. Returns the versioned agent manifest as a JSON string.

Explained in [Tools: Error codes and the agent manifest](https://ryvn-dev.github.io/kait/guide/tools/index.md#error-codes-and-the-agent-manifest). Reference: [`manifestJson` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/manifest-json.html).

## maxFileBytes

Property in `kait-api`, experimental, inside `createAgent { }`. The most bytes of one file, sent with a message or handed over by a tool with `toolFile`; default 16 MiB.

Explained in [Files: Limits](https://ryvn-dev.github.io/kait/guide/files/index.md#limits). Reference: [`maxFileBytes` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/max-file-bytes.html).

## maxFileBytesPerRun

Property in `kait-api`, experimental, inside `createAgent { }`. The most bytes all files of one run have together; default 64 MiB.

Explained in [Files: Limits](https://ryvn-dev.github.io/kait/guide/files/index.md#limits). Reference: [`maxFileBytesPerRun` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/max-file-bytes-per-run.html).

## maxFilesPerRun

Property in `kait-api`, experimental, inside `createAgent { }`. The most files of one run, those of its message and those its tools hand over, each content counted once; default 32.

Explained in [Files: Limits](https://ryvn-dev.github.io/kait/guide/files/index.md#limits). Reference: [`maxFilesPerRun` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/max-files-per-run.html).

## maxParallelTools

Property in `kait-api`, inside `createAgent { }`. Maximum read or parallel-write tool calls executed concurrently; default 8.

Explained in [Go to production: Defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults). Reference: [`maxParallelTools` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/max-parallel-tools.html).

## maxProviderAttempts

Property in `kait-api`, inside `createAgent { }`. Cap on provider attempts across the whole run, retries, KaitRun.callModel calls and the requests of its child agents included; default 64.

Explained in [Go to production: Defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults). Reference: [`maxProviderAttempts` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/max-provider-attempts.html).

## maxReasks

Property in `kait-api`, experimental, inside `createAgent { }`. Maximum ModelTurn.reask rejections per run; default 2.

Explained in [Go to production: Defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults). Reference: [`maxReasks` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/max-reasks.html).

## maxRetries

Property in `kait-api`, inside `createAgent { }`. Retries of one model call on retryable provider failures, after its first attempt; default 3, so one call makes at most 4 attempts, and 0 turns retries off.

Explained in [Go to production: Defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults). Reference: [`maxRetries` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/max-retries.html).

## maxSteps

Property in `kait-api`, inside `createAgent { }`. Maximum model rounds per run; default 8.

Explained in [Go to production: Defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults). Reference: [`maxSteps` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/max-steps.html).

## MaxStepsExceededException

Class in `kait-api`, `import dev.ryvn.kait.MaxStepsExceededException`. Run used all maxSteps rounds without a final answer ([KAIT-E101](https://ryvn-dev.github.io/kait/errors/index.md#kait-e101)).

Explained in [`completedToolCalls`: which tool calls ran before the step limit: Use it to decide whether to look first](https://ryvn-dev.github.io/kait/completed-tool-calls/index.md#use-it-to-decide-whether-to-look-first). Reference: [`MaxStepsExceededException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-max-steps-exceeded-exception/index.html).

## maxToolOutputChars

Property in `kait-api`, experimental, inside `createAgent { }`. The most characters of one tool's output this agent sends its model; default 80,000, null for no limit.

Explained in [Go to production: Defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults). Reference: [`maxToolOutputChars` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/max-tool-output-chars.html).

## mcpTools

Function in `kait-mcp`, experimental, `import dev.ryvn.kait.mcp.mcpTools`. Imports tools from a connected MCP client as Kait tools, ready for `tools { addAll(imported) }` inside `createAgent`.

Explained in [Tools: MCP tools (experimental)](https://ryvn-dev.github.io/kait/guide/tools/index.md#mcp-tools-experimental). Reference: [`mcpTools` in kait-mcp](https://ryvn-dev.github.io/kait/api/kait-mcp/dev.ryvn.kait.mcp/mcp-tools.html).

## Message

Interface in `kait-api`, `import dev.ryvn.kait.Message`. One conversation message.

Explained in [Testing: Start and resume a stored run](https://ryvn-dev.github.io/kait/guide/testing/index.md#start-and-resume-a-stored-run). Reference: [`Message` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-message/index.html).

## messageFile

Function in `kait-api`, experimental, `import dev.ryvn.kait.messageFile`. Experimental, for authors of a provider module.

Explained in [Files: Sending files with a message](https://ryvn-dev.github.io/kait/guide/files/index.md#sending-files-with-a-message). Reference: [`messageFile` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/message-file.html).

## MessageFiles

Class in `kait-api`, experimental, `import dev.ryvn.kait.MessageFiles`. What messageFile asks for the bytes.

Explained in [Files: Sending files with a message](https://ryvn-dev.github.io/kait/guide/files/index.md#sending-files-with-a-message). Reference: [`MessageFiles` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-message-files/index.html).

## middleware

Function in `kait-api`, inside `createAgent { }`. Registers middleware hooks around the run, model calls, and tool calls.

Explained in [Go to production: Defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults). Reference: [`middleware` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/middleware.html).

## MiddlewareBuilder

Class in `kait-api`, `import dev.ryvn.kait.MiddlewareBuilder`. Builder registering middleware and individual hooks.

Reference: [`MiddlewareBuilder` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-middleware-builder/index.html).

## model

Property in `kait-api`, inside `createAgent { }`. The chat model used for every model call; required, building without it fails with [KAIT-E216](https://ryvn-dev.github.io/kait/errors/index.md#kait-e216).

Explained in [Delegating to another agent](https://ryvn-dev.github.io/kait/guide/delegation/index.md). Reference: [`model` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/model.html).

## ModelCallLimitMiddleware

Class in `kait-core`, `import dev.ryvn.kait.core.ModelCallLimitMiddleware`. Limits logical model calls per run; safe to share across runs.

Explained in [Limits, retries and middleware: Advanced: middleware hooks](https://ryvn-dev.github.io/kait/production/index.md#advanced-middleware-hooks). Reference: [`ModelCallLimitMiddleware` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-model-call-limit-middleware/index.html).

## modelCallLimitMiddleware

Function in `kait-core`, `import dev.ryvn.kait.core.modelCallLimitMiddleware`. Fails the run on model call maxModelCalls + 1; the count includes the first call, and the built-in retries of one call do not count.

Explained in [Delegating to another agent: Limits](https://ryvn-dev.github.io/kait/guide/delegation/index.md#limits). Reference: [`modelCallLimitMiddleware` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/model-call-limit-middleware.html).

## ModelCallRecord

Class in `kait-middleware`, `import dev.ryvn.kait.middleware.ModelCallRecord`. One model call as seen by AgentListener.onModelCall; on failure usage and finishReason are null and error is set.

Explained in [Limits, retries and middleware: Production middleware](https://ryvn-dev.github.io/kait/production/index.md#production-middleware). Reference: [`ModelCallRecord` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/-model-call-record/index.html).

## modelCallTimeout

Property in `kait-api`, inside `createAgent { }`. Bound on each provider request, and on a stream on the wait for each chunk; default null, so only timeout bounds a call.

Explained in [Go to production: Defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults). Reference: [`modelCallTimeout` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/model-call-timeout.html).

## ModelChunk

Class in `kait-api`, `import dev.ryvn.kait.ModelChunk`. One streamed provider chunk; empty chunks are heartbeats.

Reference: [`ModelChunk` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-model-chunk/index.html).

## ModelPort

Interface in `kait-api`, experimental, `import dev.ryvn.kait.ModelPort`. Model operations a capability calls; guarantees says what the runtime enforces.

Reference: [`ModelPort` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-model-port/index.html).

## ModelPortRequest

Class in `kait-api`, experimental, `import dev.ryvn.kait.ModelPortRequest`. One call through a ModelPort; a plain class.

Explained in [Streamed events: Events from a run scope](https://ryvn-dev.github.io/kait/events/index.md#events-from-a-run-scope). Reference: [`ModelPortRequest` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-model-port-request/index.html).

## ModelRefusalException

Class in `kait-api`, `import dev.ryvn.kait.ModelRefusalException`. Model refused the request ([KAIT-E117](https://ryvn-dev.github.io/kait/errors/index.md#kait-e117)); refusal text is not answer text.

Explained in [Structured output: How the reply is checked](https://ryvn-dev.github.io/kait/guide/structured-output/index.md#how-the-reply-is-checked). Reference: [`ModelRefusalException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-model-refusal-exception/index.html).

## ModelRequest

Class in `kait-api`, `import dev.ryvn.kait.ModelRequest`. One logical model call as seen by middleware and providers; options are set, and changed copies derived, with the `with` functions.

Explained in [Limits, retries and middleware: Advanced: middleware hooks](https://ryvn-dev.github.io/kait/production/index.md#advanced-middleware-hooks). Reference: [`ModelRequest` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-model-request/index.html).

## ModelResponse

Class in `kait-api`, `import dev.ryvn.kait.ModelResponse`. One provider response.

Explained in [Limits, retries and middleware: Advanced: middleware hooks](https://ryvn-dev.github.io/kait/production/index.md#advanced-middleware-hooks). Reference: [`ModelResponse` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-model-response/index.html).

## ModelTurn

Interface in `kait-api`, `import dev.ryvn.kait.ModelTurn`. Handle for rejecting the current answer from afterModel.

Reference: [`ModelTurn` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-model-turn/index.html).

## MoveEvent

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.MoveEvent`. What can happen outside the model in a sequence of searchMoves; id is its name in a report.

Explained in [Search the model's moves: A rule](https://ryvn-dev.github.io/kait/guide/search-moves/index.md#a-rule). Reference: [`MoveEvent` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-move-event/index.html).

## MoveOutcome

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.MoveOutcome`. What a rule of searchMoves looks at, at the end of a sequence.

Reference: [`MoveOutcome` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-move-outcome/index.html).

## MoveProcess

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.MoveProcess`. What searchMoves builds an application from; made anew for every sequence, and again after a restart.

Reference: [`MoveProcess` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-move-process/index.html).

## MoveScenario

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.MoveScenario`. The scenario of searchMoves.

Reference: [`MoveScenario` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-move-scenario/index.html).

## MoveWrite

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.MoveWrite`. One write of a sequence of searchMoves, as the store and the outside system have it.

Explained in [Search the model's moves: A rule](https://ryvn-dev.github.io/kait/guide/search-moves/index.md#a-rule). Reference: [`MoveWrite` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-move-write/index.html).

## NextToolCall

Class in `kait-api`, experimental, `import dev.ryvn.kait.NextToolCall`. The call that reads on where a ToolContent stops.

Reference: [`NextToolCall` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-next-tool-call/index.html).

## oldToolResultsMiddleware

Function in `kait-middleware`, experimental, `import dev.ryvn.kait.middleware.oldToolResultsMiddleware`. Sends the results of tools whole for the last keepExchanges exchanges only, and one line in place of each older one.

Explained in [Old tool results](https://ryvn-dev.github.io/kait/guide/old-tool-results/index.md). Reference: [`oldToolResultsMiddleware` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/old-tool-results-middleware.html).

## onToolError

Property in `kait-api`, experimental, inside `createAgent { }`. Called once with the tool's name and the failure for each tool call that failed while the model reads an error result in its place.

Explained in [Tools: When a tool fails](https://ryvn-dev.github.io/kait/guide/tools/index.md#when-a-tool-fails). Reference: [`onToolError` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/on-tool-error.html).

## openAi

Function in `kait-openai`, `import dev.ryvn.kait.openai.openAi`. Connects an agent to an OpenAI model, or to a server that speaks the same API, such as Ollama.

Explained in [Models: OpenAI and compatible servers](https://ryvn-dev.github.io/kait/guide/models/index.md#openai-and-compatible-servers). Reference: [`openAi` in kait-openai](https://ryvn-dev.github.io/kait/api/kait-openai/dev.ryvn.kait.openai/open-ai.html).

## OpenAiApi

Class in `kait-openai`, `import dev.ryvn.kait.openai.OpenAiApi`. Which OpenAI HTTP API an OpenAiChatModel speaks.

Explained in [Models: OpenAI and compatible servers](https://ryvn-dev.github.io/kait/guide/models/index.md#openai-and-compatible-servers). Reference: [`OpenAiApi` in kait-openai](https://ryvn-dev.github.io/kait/api/kait-openai/dev.ryvn.kait.openai/-open-ai-api/index.html).

## OpenAiChatModel

Class in `kait-openai`, `import dev.ryvn.kait.openai.OpenAiChatModel`. OpenAI ChatModel that openAi returns, for OpenAI and OpenAI-compatible endpoints; Kotlin names spell the provider `OpenAi`.

Explained in [Models: OpenAI and compatible servers](https://ryvn-dev.github.io/kait/guide/models/index.md#openai-and-compatible-servers). Reference: [`OpenAiChatModel` in kait-openai](https://ryvn-dev.github.io/kait/api/kait-openai/dev.ryvn.kait.openai/-open-ai-chat-model/index.html).

## openFile

Function in `kait-api`, experimental, `import dev.ryvn.kait.openFile`. Opens file id of run runId, a part of AgentResult.files, for owner; close the stream.

Explained in [Files](https://ryvn-dev.github.io/kait/guide/files/index.md). Reference: [`openFile` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/open-file.html).

## openTelemetryListener

Function in `kait-otel`, experimental, `import dev.ryvn.kait.otel.openTelemetryListener`. A listener for `listenerMiddleware` that reports each run to tracer as spans without content.

Explained in [Tracing with OpenTelemetry](https://ryvn-dev.github.io/kait/guide/tracing/index.md). Reference: [`openTelemetryListener` in kait-otel](https://ryvn-dev.github.io/kait/api/kait-otel/dev.ryvn.kait.otel/open-telemetry-listener.html).

## openTelemetryMetrics

Function in `kait-otel`, experimental, `import dev.ryvn.kait.otel.openTelemetryMetrics`. A listener for `listenerMiddleware` that records model calls, tokens, tool calls and runs with meter.

Explained in [Tracing with OpenTelemetry: Metrics](https://ryvn-dev.github.io/kait/guide/tracing/index.md#metrics). Reference: [`openTelemetryMetrics` in kait-otel](https://ryvn-dev.github.io/kait/api/kait-otel/dev.ryvn.kait.otel/open-telemetry-metrics.html).

## OpenWrite

Class in `kait-core`, experimental, `import dev.ryvn.kait.core.OpenWrite`. A write that was started and has no recorded end, as openWrites lists it.

Reference: [`OpenWrite` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-open-write/index.html).

## openWrites

Function in `kait-core`, experimental, `import dev.ryvn.kait.core.openWrites`. At most limit writes that were started and have no recorded end, over all runs of this store that are not finished, the oldest first; pass the last one as after to get the next.

Explained in [File tools: When a write has no known end](https://ryvn-dev.github.io/kait/guide/file-tools/index.md#when-a-write-has-no-known-end). Reference: [`openWrites` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/open-writes.html).

## outputGuardrailMiddleware

Function in `kait-middleware`, `import dev.ryvn.kait.middleware.outputGuardrailMiddleware`. Checks every final answer with check; responses that call tools are skipped, and a blank name throws IllegalArgumentException.

Explained in [Go to production: Production controls](https://ryvn-dev.github.io/kait/guide/production/index.md#production-controls). Reference: [`outputGuardrailMiddleware` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/output-guardrail-middleware.html).

## Passage

Class in `kait-rag`, experimental, `import dev.ryvn.kait.rag.Passage`. One piece of a document, as an index stores and returns it.

Explained in [Answers from your documents: Your own index](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#your-own-index). Reference: [`Passage` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/-passage/index.html).

## PassageAbility

Class in `kait-rag`, experimental, `import dev.ryvn.kait.rag.PassageAbility`. What a PassageSearch can do beside `search` and `fetch`.

Explained in [Answers from your documents: Which tool for which question](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#which-tool-for-which-question). Reference: [`PassageAbility` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/-passage-ability/index.html).

## PassageCursor

Object in `kait-rag`, experimental, `import dev.ryvn.kait.rag.PassageCursor`. Builds cursors that are bound to the scope and to the query, terms or list they were made for, for authors of a PassageSearch.

Explained in [Answers from your documents: Your own index](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#your-own-index). Reference: [`PassageCursor` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/-passage-cursor/index.html).

## PassageMatches

Class in `kait-rag`, experimental, `import dev.ryvn.kait.rag.PassageMatches`. One page of what PassageSearch.findText found, in document order, with the number of all matches.

Reference: [`PassageMatches` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/-passage-matches/index.html).

## PassagePage

Class in `kait-rag`, experimental, `import dev.ryvn.kait.rag.PassagePage`. One page of search results, best match first.

Explained in [Answers from your documents: Your own index](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#your-own-index). Reference: [`PassagePage` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/-passage-page/index.html).

## PassageSearch

Interface in `kait-rag`, experimental, `import dev.ryvn.kait.rag.PassageSearch`. The one interface a document index implements for searchTools.

Explained in [Answers from your documents: Your own index](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#your-own-index). Reference: [`PassageSearch` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/-passage-search/index.html).

## PdfDocument

Class in `kait-rag-pdf`, experimental, `import dev.ryvn.kait.rag.pdf.PdfDocument`. The text of a PDF by page, from readPdf.

Reference: [`PdfDocument` in kait-rag-pdf](https://ryvn-dev.github.io/kait/api/kait-rag-pdf/dev.ryvn.kait.rag.pdf/-pdf-document/index.html).

## PendingApproval

Class in `kait-api`, experimental, `import dev.ryvn.kait.PendingApproval`. One tool call a paused turn waits for a person to approve or reject; see Turn.AwaitingApproval.

Explained in [Approval turns (experimental): Declaring a tool that needs a person](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#declaring-a-tool-that-needs-a-person). Reference: [`PendingApproval` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-pending-approval/index.html).

## pendingApprovals

Function in `kait-api`, experimental, `import dev.ryvn.kait.pendingApprovals`. The approvals the paused turn runId of owner still waits for, in call order.

Explained in [Approval turns (experimental): How to decide and resume](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#how-to-decide-and-resume). Reference: [`pendingApprovals` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/pending-approvals.html).

## pendingApprovalsFor

Function in `kait-api`, experimental, `import dev.ryvn.kait.pendingApprovalsFor`. The pending approvals of the paused turn runId that the tool's approver rule accepts approver for, each with the call's arguments, for a person who is not the turn's owner.

Explained in [Approval turns (experimental): How to decide and resume](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#how-to-decide-and-resume). Reference: [`pendingApprovalsFor` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/pending-approvals-for.html).

## pinnedMcpTools

Function in `kait-mcp`, experimental, `import dev.ryvn.kait.mcp.pinnedMcpTools`. Imports the tools named in pins, and only those, as mcpTools does, after checking that the server still describes each one with the text a person reviewed.

Explained in [Tools: MCP tools (experimental)](https://ryvn-dev.github.io/kait/guide/tools/index.md#mcp-tools-experimental). Reference: [`pinnedMcpTools` in kait-mcp](https://ryvn-dev.github.io/kait/api/kait-mcp/dev.ryvn.kait.mcp/pinned-mcp-tools.html).

## ProcessStopped

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.ProcessStopped`. The process of a FaultyStore stopped here.

Reference: [`ProcessStopped` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-process-stopped/index.html).

## ProviderException

Class in `kait-api`, `import dev.ryvn.kait.ProviderException`. Provider call failed ([KAIT-E301](https://ryvn-dev.github.io/kait/errors/index.md#kait-e301)).

Explained in [Testing: A scripted error, and what the agent sent](https://ryvn-dev.github.io/kait/guide/testing/index.md#a-scripted-error-and-what-the-agent-sent). Reference: [`ProviderException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-provider-exception/index.html).

## providerFailure

Function in `kait-api`, experimental, `import dev.ryvn.kait.providerFailure`. A ProviderException with statusCode, message and cause for a provider adapter that read more from the response.

Reference: [`providerFailure` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/provider-failure.html).

## RateLimitException

Class in `kait-api`, `import dev.ryvn.kait.RateLimitException`. Provider rate limit hit ([KAIT-E302](https://ryvn-dev.github.io/kait/errors/index.md#kait-e302)); retry after retryAfter when the provider said how long to wait.

Explained in [Ktor error mapping: KAIT codes](https://ryvn-dev.github.io/kait/ktor-errors/index.md#kait-codes). Reference: [`RateLimitException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-rate-limit-exception/index.html).

## readChildren

Function in `kait-strategies`, experimental, `import dev.ryvn.kait.strategies.readChildren`. Asks several read-only branches at once and keeps their answers in the execution store.

Explained in [Ask several, keep n: Stored: readChildren](https://ryvn-dev.github.io/kait/guide/ask-several/index.md#stored-readchildren). Reference: [`readChildren` in kait-strategies](https://ryvn-dev.github.io/kait/api/kait-strategies/dev.ryvn.kait.strategies/read-children.html).

## ReadOnlyDatabase

Class in `kait-tools-sql`, experimental, `import dev.ryvn.kait.tools.sql.ReadOnlyDatabase`. A database that sqlTools can read and cannot write.

Explained in [SQL tools: Add it to an agent](https://ryvn-dev.github.io/kait/guide/sql-tools/index.md#add-it-to-an-agent). Reference: [`ReadOnlyDatabase` in kait-tools-sql](https://ryvn-dev.github.io/kait/api/kait-tools-sql/dev.ryvn.kait.tools.sql/-read-only-database/index.html).

## readPdf

Function in `kait-rag-pdf`, experimental, `import dev.ryvn.kait.rag.pdf.readPdf`. Reads the text of the PDF in file, page by page, for an index of `kait-rag`.

Explained in [Answers from your documents: Chat with a PDF](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#chat-with-a-pdf). Reference: [`readPdf` in kait-rag-pdf](https://ryvn-dev.github.io/kait/api/kait-rag-pdf/dev.ryvn.kait.rag.pdf/read-pdf.html).

## ReadStepFailedException

Class in `kait-api`, experimental, `import dev.ryvn.kait.ReadStepFailedException`. A read step has a recorded failure in the execution store ([KAIT-E148](https://ryvn-dev.github.io/kait/errors/index.md#kait-e148)), so its block is not run again.

Explained in [Durable steps: Read steps](https://ryvn-dev.github.io/kait/durable-steps/index.md#read-steps). Reference: [`ReadStepFailedException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-read-step-failed-exception/index.html).

## ReadStepFailure

Class in `kait-api`, experimental, `import dev.ryvn.kait.ReadStepFailure`. Why a read step is recorded as failed, for ReadStepFailedException.

Reference: [`ReadStepFailure` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-read-step-failure/index.html).

## ReadStepNotStoredException

Class in `kait-api`, experimental, `import dev.ryvn.kait.ReadStepNotStoredException`. The block of a read step ended, and the execution store refused or failed to record how ([KAIT-E147](https://ryvn-dev.github.io/kait/errors/index.md#kait-e147)).

Explained in [Durable steps: Read steps](https://ryvn-dev.github.io/kait/durable-steps/index.md#read-steps). Reference: [`ReadStepNotStoredException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-read-step-not-stored-exception/index.html).

## readTool

Function in `kait-api`, inside `tools { }`. Gives the model a tool that reads.

Explained in [Tools: A read tool](https://ryvn-dev.github.io/kait/guide/tools/index.md#a-read-tool). Reference: [`readTool` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tools-builder/read-tool.html).

## ReasoningEffort

Class in `kait-openai`, experimental, `import dev.ryvn.kait.openai.ReasoningEffort`. A reasoning effort sent as `reasoning_effort` (Chat Completions) or `reasoning.effort` (Responses), for the openAi overload that takes it.

Explained in [Models: Reasoning effort and other provider options](https://ryvn-dev.github.io/kait/guide/models/index.md#reasoning-effort-and-other-provider-options). Reference: [`ReasoningEffort` in kait-openai](https://ryvn-dev.github.io/kait/api/kait-openai/dev.ryvn.kait.openai/-reasoning-effort/index.html).

## reconcileCompleted

Function in `kait-core`, experimental, `import dev.ryvn.kait.core.reconcileCompleted`. Records that the work of started step step of run runId was done, with result, as the runtime records it itself.

Explained in [Run a plan: After a restart or a timeout: a write that may have run](https://ryvn-dev.github.io/kait/guide/run-a-plan/index.md#after-a-restart-or-a-timeout-a-write-that-may-have-run). Reference: [`reconcileCompleted` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/reconcile-completed.html).

## reconcileFailed

Function in `kait-core`, experimental, `import dev.ryvn.kait.core.reconcileFailed`. Records that the work of started step step of run runId did not happen and will not, for reason, as the runtime records a failure itself.

Explained in [Run a plan: After a restart or a timeout: a write that may have run](https://ryvn-dev.github.io/kait/guide/run-a-plan/index.md#after-a-restart-or-a-timeout-a-write-that-may-have-run). Reference: [`reconcileFailed` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/reconcile-failed.html).

## recordedWrite

Function in `kait-core`, experimental, `import dev.ryvn.kait.core.recordedWrite`. Makes one write and records it, without an agent or a model.

Explained in [Record a write of your own code](https://ryvn-dev.github.io/kait/guide/record-a-write/index.md). Reference: [`recordedWrite` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/recorded-write.html).

## RecordedWrites

Class in `kait-core`, experimental, `import dev.ryvn.kait.core.RecordedWrites`. RecordedWrite and `runScope` on store for Java and for other code that blocks.

Explained in [Record a write of your own code: From Java](https://ryvn-dev.github.io/kait/guide/record-a-write/index.md#from-java). Reference: [`RecordedWrites` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-recorded-writes/index.html).

## RecoveredTurn

Interface in `kait-core`, experimental, `import dev.ryvn.kait.core.RecoveredTurn`. What recoverTurns found of one turn that is neither finished nor just waiting for an approval.

Explained in [Finish the runs a stopped instance left](https://ryvn-dev.github.io/kait/recipes/finish-stopped-runs/index.md). Reference: [`RecoveredTurn` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-recovered-turn/index.html).

## recoverTurns

Function in `kait-core`, experimental, `import dev.ryvn.kait.core.recoverTurns`. Resumes the turns of this agent whose worker is gone, one after another, and returns what it found.

Explained in [Finish the runs a stopped instance left](https://ryvn-dev.github.io/kait/recipes/finish-stopped-runs/index.md). Reference: [`recoverTurns` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/recover-turns.html).

## requestStop

Function in `kait-api`, experimental, `import dev.ryvn.kait.requestStop`. Asks the turn runId of owner to stop, as `ExecutionStore.stopRun` of kait-core does for a caller who holds the store, with the same owner check as resume; it may run in this process or another one.

Explained in [Conversation and execution stores: Execution store](https://ryvn-dev.github.io/kait/stores/index.md#execution-store). Reference: [`requestStop` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/request-stop.html).

## requireApproval

Function in `kait-api`, experimental, inside `tools { }`. Declares how a write tool's calls are approved, for `writeTool(..., approval = ...)`.

Explained in [Approval by a person (experimental): Ask when a limit is passed](https://ryvn-dev.github.io/kait/guide/approval/index.md#ask-when-a-limit-is-passed). Reference: [`requireApproval` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tools-builder/require-approval.html).

## restrictTools

Function in `kait-api`, inside `createAgent { }`. Adds an agent-wide veto check, run after the tool's own allow check and before wrapToolCall middleware, and again before each retry of the call.

Explained in [Tools: A write tool](https://ryvn-dev.github.io/kait/guide/tools/index.md#a-write-tool). Reference: [`restrictTools` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/restrict-tools.html).

## resume

Function in `kait-api`, experimental, `import dev.ryvn.kait.resume`. Continues the paused turn runId of owner after recording decisions in the execution store.

Explained in [Approval by a person (experimental): Start, decide, resume](https://ryvn-dev.github.io/kait/guide/approval/index.md#start-decide-resume). Reference: [`resume` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/resume.html).

## RetryMiddleware

Class in `kait-core`, `import dev.ryvn.kait.core.RetryMiddleware`. Retries retryable provider failures with jittered exponential backoff, or after the wait the provider asked for.

Explained in [Limits, retries and middleware: Advanced: middleware hooks](https://ryvn-dev.github.io/kait/production/index.md#advanced-middleware-hooks). Reference: [`RetryMiddleware` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-retry-middleware/index.html).

## retryMiddleware

Function in `kait-core`, `import dev.ryvn.kait.core.retryMiddleware`. Creates retry middleware with the given bounds; a negative count, a wait that is not positive and finite, or a maxBackoff under initialBackoff, fails with [KAIT-E214](https://ryvn-dev.github.io/kait/errors/index.md#kait-e214).

Explained in [Go to production: Defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults). Reference: [`retryMiddleware` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/retry-middleware.html).

## RunBudget

Object in `kait-api`, experimental, `import dev.ryvn.kait.RunBudget`. Experimental runtime seam, not for applications.

Reference: [`RunBudget` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-run-budget/index.html).

## RunCancelledException

Class in `kait-api`, experimental, `import dev.ryvn.kait.RunCancelledException`. The run was cancelled before it finished ([KAIT-E130](https://ryvn-dev.github.io/kait/errors/index.md#kait-e130)).

Explained in [Streamed events: Starting a run once and observing it](https://ryvn-dev.github.io/kait/events/index.md#starting-a-run-once-and-observing-it). Reference: [`RunCancelledException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-run-cancelled-exception/index.html).

## RunCapacityException

Class in `kait-api`, experimental, `import dev.ryvn.kait.RunCapacityException`. The registry holds maxRuns unfinished runs or was closed, so run runId was not started ([KAIT-E131](https://ryvn-dev.github.io/kait/errors/index.md#kait-e131)).

Explained in [Streamed events: Starting a run once and observing it](https://ryvn-dev.github.io/kait/events/index.md#starting-a-run-once-and-observing-it). Reference: [`RunCapacityException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-run-capacity-exception/index.html).

## RunEnd

Interface in `kait-api`, `import dev.ryvn.kait.RunEnd`. How a run ended, reported to afterAgent hooks.

Explained in [Limits, retries and middleware: Advanced: middleware hooks](https://ryvn-dev.github.io/kait/production/index.md#advanced-middleware-hooks). Reference: [`RunEnd` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-run-end/index.html).

## RunEventGapException

Class in `kait-api`, experimental, `import dev.ryvn.kait.RunEventGapException`. An observer needs run events that are no longer kept ([KAIT-E128](https://ryvn-dev.github.io/kait/errors/index.md#kait-e128)); firstMissingSequence is the first it cannot get.

Explained in [Streamed events: Starting a run once and observing it](https://ryvn-dev.github.io/kait/events/index.md#starting-a-run-once-and-observing-it). Reference: [`RunEventGapException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-run-event-gap-exception/index.html).

## runIdFor

Function in `kait-ktor`, experimental, `import dev.ryvn.kait.ktor.runIdFor`. The registry run id the run routes use for runId of the authenticated principalId, for your own routes such as one that cancels a run; throws IllegalArgumentException for a blank argument.

Explained in [Ktor: Runs that are stored](https://ryvn-dev.github.io/kait/guide/ktor/index.md#runs-that-are-stored). Reference: [`runIdFor` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/run-id-for.html).

## RunLeases

Interface in `kait-api`, experimental, `import dev.ryvn.kait.RunLeases`. An ExecutionStore that lets one worker at a time hold a run under a lease, so that another worker can continue a run whose worker stopped without running a started step twice.

Explained in [Run a plan: After a restart or a timeout: a write that may have run](https://ryvn-dev.github.io/kait/guide/run-a-plan/index.md#after-a-restart-or-a-timeout-a-write-that-may-have-run). Reference: [`RunLeases` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-run-leases/index.html).

## RunOutcome

Class in `kait-api`, `import dev.ryvn.kait.RunOutcome`. Coarse classification of how a run ended, carried by KaitException.

Explained in [Tools: A write tool](https://ryvn-dev.github.io/kait/guide/tools/index.md#a-write-tool). Reference: [`RunOutcome` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-run-outcome/index.html).

## RunRecords

Interface in `kait-api`, experimental, `import dev.ryvn.kait.RunRecords`. An ExecutionStore that keeps, for each run, the ordered events behind its state, so that one call tells a person what happened to a run that stopped.

Explained in [Conversation and execution stores: Execution store](https://ryvn-dev.github.io/kait/stores/index.md#execution-store). Reference: [`RunRecords` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-run-records/index.html).

## RunRegistry

Class in `kait-api`, experimental, `import dev.ryvn.kait.RunRegistry`. Runs each turn of agent once under a caller-supplied run id and lets any number of observers watch it by that id; observing never runs anything.

Explained in [Streamed events: De-duplicating and resuming](https://ryvn-dev.github.io/kait/events/index.md#de-duplicating-and-resuming). Reference: [`RunRegistry` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-run-registry/index.html).

## runScope

Function in `kait-core`, experimental, `import dev.ryvn.kait.core.runScope`. Runs block as run runId of this store, without an agent and without a model.

Function in `kait-api`, experimental, `import dev.ryvn.kait.runScope`. Runs block as plain Kotlin over managed operations, as one run for the agent's middleware; see KaitRunScope.

Explained in [Run a plan: The whole plan](https://ryvn-dev.github.io/kait/guide/run-a-plan/index.md#the-whole-plan). Reference: [`runScope` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/run-scope.html), [`runScope` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/run-scope.html).

## RunSnapshot

Class in `kait-api`, experimental, `import dev.ryvn.kait.RunSnapshot`. The stored snapshot of a run.

Explained in [Conversation and execution stores: Execution store](https://ryvn-dev.github.io/kait/stores/index.md#execution-store). Reference: [`RunSnapshot` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-run-snapshot/index.html).

## RunStartConflictException

Class in `kait-api`, experimental, `import dev.ryvn.kait.RunStartConflictException`. The run was already started under this id with a different request ([KAIT-E129](https://ryvn-dev.github.io/kait/errors/index.md#kait-e129)); this request was not run.

Explained in [Streamed events: Starting a run once and observing it](https://ryvn-dev.github.io/kait/events/index.md#starting-a-run-once-and-observing-it). Reference: [`RunStartConflictException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-run-start-conflict-exception/index.html).

## RunStatus

Class in `kait-api`, experimental, `import dev.ryvn.kait.RunStatus`. Lifecycle of a durable run; only Finished runs are left out of ExecutionStore.listResumableRuns.

Explained in [Search the model's moves: The application](https://ryvn-dev.github.io/kait/guide/search-moves/index.md#the-application). Reference: [`RunStatus` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-run-status/index.html).

## RunStop

Class in `kait-core`, experimental, `import dev.ryvn.kait.core.RunStop`. What became of a request to stop a run, as the store has it when `stopRun` or `runStop` read it.

Reference: [`RunStop` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-run-stop/index.html).

## runStop

Function in `kait-core`, experimental, `import dev.ryvn.kait.core.runStop`. What became of the last request to stop run runId, also once the run is finished; null when nobody asked it to stop, or the store does not have it.

Explained in [Durable steps: Stopping a run](https://ryvn-dev.github.io/kait/durable-steps/index.md#stopping-a-run). Reference: [`runStop` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/run-stop.html).

## RunStops

Interface in `kait-api`, experimental, `import dev.ryvn.kait.RunStops`. An ExecutionStore that takes a request to stop a run from anyone who has the run's id, also while a worker runs it.

Explained in [Conversation and execution stores: Execution store](https://ryvn-dev.github.io/kait/stores/index.md#execution-store). Reference: [`RunStops` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-run-stops/index.html).

## RunSummary

Class in `kait-middleware`, `import dev.ryvn.kait.middleware.RunSummary`. End-of-run totals passed to AgentListener.onRunEnd.

Explained in [Limits, retries and middleware: Production middleware](https://ryvn-dev.github.io/kait/production/index.md#production-middleware). Reference: [`RunSummary` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/-run-summary/index.html).

## RunToolCall

Class in `kait-api`, experimental, `import dev.ryvn.kait.RunToolCall`. One tool call the model asked for in a run that is over for its run, and how it ended.

Explained in [Tools: A long output](https://ryvn-dev.github.io/kait/guide/tools/index.md#a-long-output). Reference: [`RunToolCall` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-run-tool-call/index.html).

## SavedFile

Class in `kait-api`, experimental, `import dev.ryvn.kait.SavedFile`. One file a FileStore holds, as FileStore.saved lists it.

Explained in [Conversation and execution stores: File store](https://ryvn-dev.github.io/kait/stores/index.md#file-store). Reference: [`SavedFile` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-saved-file/index.html).

## searchMoves

Function in `kait-test`, experimental, `import dev.ryvn.kait.test.searchMoves`. Searches for a sequence of model replies and outside events that makes your application break a rule of yours.

Explained in [Search the model's moves](https://ryvn-dev.github.io/kait/guide/search-moves/index.md). Reference: [`searchMoves` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/search-moves.html).

## SearchScope

Class in `kait-rag`, experimental, `import dev.ryvn.kait.rag.SearchScope`. Which passages a call may see, as exact key and value pairs, such as `SearchScope("tenant" to user.tenant, "project" to user.project)`.

Explained in [Answers from your documents: Your own index](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#your-own-index). Reference: [`SearchScope` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/-search-scope/index.html).

## searchTools

Function in `kait-rag`, experimental, `import dev.ryvn.kait.rag.searchTools`. Registers the read tools of search.

Explained in [Answer from your own documents, with sources](https://ryvn-dev.github.io/kait/recipes/answers-from-your-documents/index.md). Reference: [`searchTools` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/search-tools.html).

## searchToolsContract

Function in `kait-rag`, experimental, `import dev.ryvn.kait.rag.searchToolsContract`. What searchTools guarantees and what it does not.

Explained in [Answers from your documents: Which tool for which question](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#which-tool-for-which-question). Reference: [`searchToolsContract` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/search-tools-contract.html).

## searchToolsPrompt

Function in `kait-rag`, experimental, `import dev.ryvn.kait.rag.searchToolsPrompt`. Which of the tools of searchTools is for which kind of question, in a few lines for the system prompt.

Explained in [Answers from your documents: Which tool for which question](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#which-tool-for-which-question). Reference: [`searchToolsPrompt` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/search-tools-prompt.html).

## SettledBy

Class in `kait-core`, experimental, `import dev.ryvn.kait.core.SettledBy`. Who settled a step whose outcome was unknown, as `reconcileCompleted` or `reconcileFailed` was told.

Reference: [`SettledBy` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-settled-by/index.html).

## settledBy

Property in `kait-core`, experimental, `import dev.ryvn.kait.core.settledBy`. Who settled this step and why, or null.

Explained in [Record a write of your own code: Settle an unknown write](https://ryvn-dev.github.io/kait/guide/record-a-write/index.md#settle-an-unknown-write). Reference: [`settledBy` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/settled-by.html).

## SheetFile

Class in `kait-tools-sheets`, experimental, `import dev.ryvn.kait.tools.sheets.SheetFile`. A workbook (`.xlsx`, `.xlsm`) or CSV file somebody uploaded, for sheetTools to read and for importTo to store as a SQLite database.

Reference: [`SheetFile` in kait-tools-sheets](https://ryvn-dev.github.io/kait/api/kait-tools-sheets/dev.ryvn.kait.tools.sheets/-sheet-file/index.html).

## SheetImport

Class in `kait-tools-sheets`, experimental, `import dev.ryvn.kait.tools.sheets.SheetImport`. One table that SheetFile.importTo wrote.

Reference: [`SheetImport` in kait-tools-sheets](https://ryvn-dev.github.io/kait/api/kait-tools-sheets/dev.ryvn.kait.tools.sheets/-sheet-import/index.html).

## sheetTools

Function in `kait-tools-sheets`, experimental, `import dev.ryvn.kait.tools.sheets.sheetTools`. Gives the model three read tools over the uploaded file that file returns for the run's context.

Reference: [`sheetTools` in kait-tools-sheets](https://ryvn-dev.github.io/kait/api/kait-tools-sheets/dev.ryvn.kait.tools.sheets/sheet-tools.html).

## sheetToolsContract

Function in `kait-tools-sheets`, experimental, `import dev.ryvn.kait.tools.sheets.sheetToolsContract`. What sheetTools guarantees and what it does not; pass the namePrefix the kit was registered with.

Reference: [`sheetToolsContract` in kait-tools-sheets](https://ryvn-dev.github.io/kait/api/kait-tools-sheets/dev.ryvn.kait.tools.sheets/sheet-tools-contract.html).

## SimpleAgent

Class in `kait-api`, `import dev.ryvn.kait.SimpleAgent`. Agent without typed context, for the common case.

Explained in [Quickstart: Your first agent](https://ryvn-dev.github.io/kait/quickstart/index.md#your-first-agent). Reference: [`SimpleAgent` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-simple-agent/index.html).

## Source

Class in `kait-rag`, experimental, `import dev.ryvn.kait.rag.Source`. A citable passage that a tool of searchTools returned to the model, whole or as an excerpt.

Explained in [Answers from your documents: Chat with a PDF](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#chat-with-a-pdf). Reference: [`Source` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/-source/index.html).

## sources

Function in `kait-rag`, experimental, `import dev.ryvn.kait.rag.sources`. What the tools of searchTools returned to the model in this run, each source once, in the order it came.

Explained in [Answers from your documents: Chat with a PDF](https://ryvn-dev.github.io/kait/guide/retrieval/index.md#chat-with-a-pdf). Reference: [`sources` in kait-rag](https://ryvn-dev.github.io/kait/api/kait-rag/dev.ryvn.kait.rag/sources.html).

## sqlTools

Function in `kait-tools-sql`, experimental, `import dev.ryvn.kait.tools.sql.sqlTools`. Gives the model three read tools over the database that database returns for the run's context.

Explained in [SQL tools: Add it to an agent](https://ryvn-dev.github.io/kait/guide/sql-tools/index.md#add-it-to-an-agent). Reference: [`sqlTools` in kait-tools-sql](https://ryvn-dev.github.io/kait/api/kait-tools-sql/dev.ryvn.kait.tools.sql/sql-tools.html).

## sqlToolsContract

Function in `kait-tools-sql`, experimental, `import dev.ryvn.kait.tools.sql.sqlToolsContract`. What sqlTools guarantees and what it does not; pass the namePrefix the kit was registered with.

Explained in [Tools: Tools in a library (experimental)](https://ryvn-dev.github.io/kait/guide/tools/index.md#tools-in-a-library-experimental). Reference: [`sqlToolsContract` in kait-tools-sql](https://ryvn-dev.github.io/kait/api/kait-tools-sql/dev.ryvn.kait.tools.sql/sql-tools-contract.html).

## start

Function in `kait-api`, experimental, `import dev.ryvn.kait.start`. Runs one turn as Agent.invoke does, under the stable runId.

Explained in [Testing: Start and resume a stored run](https://ryvn-dev.github.io/kait/guide/testing/index.md#start-and-resume-a-stored-run). Reference: [`start` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/start.html).

## StepKey

Class in `kait-api`, experimental, `import dev.ryvn.kait.StepKey`. Identity of a durable step in a run.

Explained in [Run a plan: After a restart or a timeout: a write that may have run](https://ryvn-dev.github.io/kait/guide/run-a-plan/index.md#after-a-restart-or-a-timeout-a-write-that-may-have-run). Reference: [`StepKey` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-step-key/index.html).

## StepRecord

Class in `kait-api`, experimental, `import dev.ryvn.kait.StepRecord`. What the store knows about one step; the subclass is the state, so an unknown outcome cannot be mistaken for a result.

Explained in [Search for a history that writes twice: A recovery that passes](https://ryvn-dev.github.io/kait/guide/verify/index.md#a-recovery-that-passes). Reference: [`StepRecord` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-step-record/index.html).

## StoppingDriver

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.StoppingDriver`. HostProcess.stopping for a service whose framework opens its connections from configuration.

Explained in [Test a service on Quarkus or Spring Boot](https://ryvn-dev.github.io/kait/guide/quarkus-spring-boot/index.md). Reference: [`StoppingDriver` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-stopping-driver/index.html).

## StopRequest

Class in `kait-api`, experimental, `import dev.ryvn.kait.StopRequest`. A stored request to stop a run (RunStops).

Reference: [`StopRequest` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-stop-request/index.html).

## stopRun

Function in `kait-core`, experimental, `import dev.ryvn.kait.core.stopRun`. Asks run runId to stop and returns what the run has done so far.

Explained in [Durable steps: Stopping a run](https://ryvn-dev.github.io/kait/durable-steps/index.md#stopping-a-run). Reference: [`stopRun` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/stop-run.html).

## StoreConnectionException

Class in `kait-api`, experimental, `import dev.ryvn.kait.StoreConnectionException`. An execution store failed in a call for run runId, because it lost its connection, could not open one or its database failed, so a change the call made may or may not have been stored ([KAIT-E143](https://ryvn-dev.github.io/kait/errors/index.md#kait-e143)).

Explained in [Durable steps: What it guarantees](https://ryvn-dev.github.io/kait/durable-steps/index.md#what-it-guarantees). Reference: [`StoreConnectionException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-store-connection-exception/index.html).

## StoredContentCodec

Interface in `kait-store-jdbc`, experimental, `import dev.ryvn.kait.store.jdbc.StoredContentCodec`. Turns the content a JDBC store is about to write into other bytes, and back when the store reads it, to encrypt it say.

Explained in [Encrypt stored text: A codec with AES-GCM](https://ryvn-dev.github.io/kait/guide/encrypt-stored-text/index.md#a-codec-with-aes-gcm). Reference: [`StoredContentCodec` in kait-store-jdbc](https://ryvn-dev.github.io/kait/api/kait-store-jdbc/dev.ryvn.kait.store.jdbc/-stored-content-codec/index.html).

## StoredPlace

Class in `kait-store-jdbc`, experimental, `import dev.ryvn.kait.store.jdbc.StoredPlace`. Where a piece of stored content is.

Explained in [Encrypt stored text: A codec with AES-GCM](https://ryvn-dev.github.io/kait/guide/encrypt-stored-text/index.md#a-codec-with-aes-gcm). Reference: [`StoredPlace` in kait-store-jdbc](https://ryvn-dev.github.io/kait/api/kait-store-jdbc/dev.ryvn.kait.store.jdbc/-stored-place/index.html).

## StoredRun

Class in `kait-api`, experimental, `import dev.ryvn.kait.StoredRun`. A run with its steps, ordered by the version that recorded them, and its approvals, in the order they were requested.

Explained in [Durable steps: Reconciling a started step](https://ryvn-dev.github.io/kait/durable-steps/index.md#reconciling-a-started-step). Reference: [`StoredRun` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-stored-run/index.html).

## StoredRuns

Class in `kait-core`, experimental, `import dev.ryvn.kait.core.StoredRuns`. What an operator does with the runs of store, for Java and for other code that blocks.

Explained in [Record a write of your own code: From Java](https://ryvn-dev.github.io/kait/guide/record-a-write/index.md#from-java). Reference: [`StoredRuns` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-stored-runs/index.html).

## StorePoint

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.StorePoint`. A change of a run that an ExecutionStore is asked to store, where a FaultyStore can fail or stop.

Reference: [`StorePoint` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-store-point/index.html).

## StoreRunScope

Class in `kait-core`, experimental, `import dev.ryvn.kait.core.StoreRunScope`. The steps of a run that has no agent, inside `runScope` on an execution store.

Reference: [`StoreRunScope` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-store-run-scope/index.html).

## stream

Function in `kait-api`, experimental, `import dev.ryvn.kait.stream`. Streams one run under the caller's runId; collect it once, since collecting again starts another run with the same id.

Explained in [Streaming: Stream tokens and tool events](https://ryvn-dev.github.io/kait/guide/streaming/index.md#stream-tokens-and-tool-events). Reference: [`stream` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/stream.html).

## streamOnlyAcceptedText

Property in `kait-api`, experimental, inside `createAgent { }`. Hold streamed text until afterModel accepts it; default false.

Explained in [Go to production: Defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults). Reference: [`streamOnlyAcceptedText` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/stream-only-accepted-text.html).

## streamResume

Function in `kait-api`, experimental, `import dev.ryvn.kait.streamResume`. The streaming form of resume.

Explained in [Approval turns (experimental): Declaring a tool that needs a person](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#declaring-a-tool-that-needs-a-person). Reference: [`streamResume` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/stream-resume.html).

## streamTurn

Function in `kait-api`, experimental, `import dev.ryvn.kait.streamTurn`. The streaming form of start.

Explained in [Delegating to another agent: Run it, and resume it](https://ryvn-dev.github.io/kait/guide/delegation/index.md#run-it-and-resume-it). Reference: [`streamTurn` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/stream-turn.html).

## StructuredCheck

Interface in `kait-api`, experimental, `import dev.ryvn.kait.StructuredCheck`. Result of StructuredOutput.check.

Reference: [`StructuredCheck` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-structured-check/index.html).

## StructuredOutput

Class in `kait-api`, experimental, `import dev.ryvn.kait.StructuredOutput`. A structured reply type, its JSON schema, and the check run on each reply.

Explained in [Ktor: One typed value](https://ryvn-dev.github.io/kait/guide/ktor/index.md#one-typed-value). Reference: [`StructuredOutput` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-structured-output/index.html).

## StructuredOutputException

Class in `kait-api`, `import dev.ryvn.kait.StructuredOutputException`. Structured output invalid after any repairs ([KAIT-E105](https://ryvn-dev.github.io/kait/errors/index.md#kait-e105), outcome `InvalidOutput`); rawReply is the model's last reply, kept off message so logs stay clean.

Explained in [Structured output: How the reply is checked](https://ryvn-dev.github.io/kait/guide/structured-output/index.md#how-the-reply-is-checked). Reference: [`StructuredOutputException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-structured-output-exception/index.html).

## StructuredOutputFailure

Class in `kait-api`, `import dev.ryvn.kait.StructuredOutputFailure`. Why structured output parsing or validation failed.

Reference: [`StructuredOutputFailure` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-structured-output-failure/index.html).

## structuredRepairAttempts

Property in `kait-api`, inside `createAgent { }`. Repair turns allowed for invalid structured output; default 1, then StructuredOutputException ([KAIT-E105](https://ryvn-dev.github.io/kait/errors/index.md#kait-e105)).

Explained in [Go to production: Defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults). Reference: [`structuredRepairAttempts` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/structured-repair-attempts.html).

## StructuredResult

Class in `kait-api`, `import dev.ryvn.kait.StructuredResult`. value is the validated model output; an `afterAgent` rewrite changes result text only, not saved history or value.

Explained in [Structured output: When the output stays invalid](https://ryvn-dev.github.io/kait/guide/structured-output/index.md#when-the-output-stays-invalid). Reference: [`StructuredResult` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-structured-result/index.html).

## summarizationMiddleware

Function in `kait-middleware`, `import dev.ryvn.kait.middleware.summarizationMiddleware`. Compacts history before a model call once estimator (default `TokenEstimator.Approximate`) puts it at triggerTokens or more.

Explained in [Old tool results: This, a summary or a shorter history](https://ryvn-dev.github.io/kait/guide/old-tool-results/index.md#this-a-summary-or-a-shorter-history). Reference: [`summarizationMiddleware` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/summarization-middleware.html).

## systemPrompt

Function in `kait-api`, inside `createAgent { }`. Computed system prompt, called before every model call with the run context and state.

Explained in [Quickstart: Ask a real model](https://ryvn-dev.github.io/kait/quickstart/index.md#ask-a-real-model). Reference: [`systemPrompt` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/system-prompt.html).

## temperature

Property in `kait-api`, inside `createAgent { }`. Sampling temperature passed to the model; default null leaves the provider default.

Reference: [`temperature` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/temperature.html).

## TextContentPart

Class in `kait-api`, `import dev.ryvn.kait.TextContentPart`. Plain-text content part; the text also stays in the message `text` field.

Reference: [`TextContentPart` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-text-content-part/index.html).

## throwOnToolError

Property in `kait-api`, inside `createAgent { }`. When true, a tool call that fails or is denied throws and ends the run; default false, so the model reads the error or the denial and the run goes on, and the caller of `invoke` is not told.

Explained in [Ktor: Errors](https://ryvn-dev.github.io/kait/guide/ktor/index.md#errors). Reference: [`throwOnToolError` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/throw-on-tool-error.html).

## timeout

Property in `kait-api`, inside `createAgent { }`. Bound on one whole run; default 120 seconds, null disables it.

Explained in [Go to production: Time limits and retries](https://ryvn-dev.github.io/kait/guide/production/index.md#time-limits-and-retries). Reference: [`timeout` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/timeout.html).

## toJson

Function in `kait-api`, experimental, `import dev.ryvn.kait.toJson`. Encodes this part as its `{type, payload}` wire envelope.

Reference: [`toJson` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/to-json.html).

## TokenEstimator

Function in `kait-api`, `import dev.ryvn.kait.TokenEstimator`. Estimates token count of messages for budgeting and summarization.

Explained in [Files: Sending files with a message](https://ryvn-dev.github.io/kait/guide/files/index.md#sending-files-with-a-message). Reference: [`TokenEstimator` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-token-estimator/index.html).

## TokenPricing

Class in `kait-api`, `import dev.ryvn.kait.TokenPricing`. Per-million-token prices used to convert Usage to cost; a negative price throws IllegalArgumentException.

Explained in [Put a cap on what a run may cost](https://ryvn-dev.github.io/kait/recipes/cap-the-cost-of-a-run/index.md). Reference: [`TokenPricing` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-token-pricing/index.html).

## Tool

Class in `kait-api`, `import dev.ryvn.kait.Tool`. A registered tool.

Explained in [Tools: MCP tools (experimental)](https://ryvn-dev.github.io/kait/guide/tools/index.md#mcp-tools-experimental). Reference: [`Tool` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool/index.html).

## ToolAdmission

Interface in `kait-api`, experimental, `import dev.ryvn.kait.ToolAdmission`. Result of Tool.admit; a denied call never runs.

Explained in [Approval turns (experimental): What is enforced where](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#what-is-enforced-where). Reference: [`ToolAdmission` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-admission/index.html).

## ToolApproval

Class in `kait-api`, experimental, `import dev.ryvn.kait.ToolApproval`. How a write tool's calls are approved by a person, declared with `requireApproval(...)` and passed to `writeTool(..., approval = ...)` or `externalTool(..., approval = ...)`.

Explained in [Tools: Tools in a library (experimental)](https://ryvn-dev.github.io/kait/guide/tools/index.md#tools-in-a-library-experimental). Reference: [`ToolApproval` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-approval/index.html).

## ToolArtifact

Class in `kait-api`, experimental, `import dev.ryvn.kait.ToolArtifact`. One piece of data a tool hands to the application beside what the model reads.

Reference: [`ToolArtifact` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-artifact/index.html).

## ToolCall

Class in `kait-api`, `import dev.ryvn.kait.ToolCall`. One model-requested tool invocation.

Explained in [Limits, retries and middleware: What a call returns](https://ryvn-dev.github.io/kait/production/index.md#what-a-call-returns). Reference: [`ToolCall` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-call/index.html).

## ToolCallLimitMiddleware

Class in `kait-core`, `import dev.ryvn.kait.core.ToolCallLimitMiddleware`. Limits tool calls per run; one instance is safe to share across concurrent runs.

Explained in [Limits, retries and middleware: Advanced: middleware hooks](https://ryvn-dev.github.io/kait/production/index.md#advanced-middleware-hooks). Reference: [`ToolCallLimitMiddleware` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/-tool-call-limit-middleware/index.html).

## toolCallLimitMiddleware

Function in `kait-core`, `import dev.ryvn.kait.core.toolCallLimitMiddleware`. Fails the run on tool call maxToolCalls + 1; the count includes the first call, and tool retries of one call do not count.

Explained in [Tools: Tools in a library (experimental)](https://ryvn-dev.github.io/kait/guide/tools/index.md#tools-in-a-library-experimental). Reference: [`toolCallLimitMiddleware` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/tool-call-limit-middleware.html).

## ToolCallOutcome

Class in `kait-api`, `import dev.ryvn.kait.ToolCallOutcome`. How a tool call ended.

Explained in [Tools: A write tool](https://ryvn-dev.github.io/kait/guide/tools/index.md#a-write-tool). Reference: [`ToolCallOutcome` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-call-outcome/index.html).

## ToolCallRecord

Class in `kait-middleware`, `import dev.ryvn.kait.middleware.ToolCallRecord`. One tool call as seen by AgentListener.onToolCall.

Explained in [Limits, retries and middleware: Production middleware](https://ryvn-dev.github.io/kait/production/index.md#production-middleware). Reference: [`ToolCallRecord` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/-tool-call-record/index.html).

## ToolCallRequest

Class in `kait-api`, `import dev.ryvn.kait.ToolCallRequest`. One gated tool call as seen by wrapToolCall and restrictions; changed copies come from the `with` functions.

Explained in [Tools: A write tool](https://ryvn-dev.github.io/kait/guide/tools/index.md#a-write-tool). Reference: [`ToolCallRequest` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-call-request/index.html).

## toolCallTimeout

Property in `kait-api`, experimental, inside `createAgent { }`. The longest each run of a tool's handler may take, retries each getting their own; default null, so only the run timeout bounds it.

Explained in [Go to production: Defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults). Reference: [`toolCallTimeout` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/tool-call-timeout.html).

## ToolContent

Class in `kait-api`, experimental, `import dev.ryvn.kait.ToolContent`. What a tool returns when a text is not all it has to give.

Explained in [Tools: Return more than text](https://ryvn-dev.github.io/kait/guide/tools/index.md#return-more-than-text). Reference: [`ToolContent` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-content/index.html).

## ToolContract

Class in `kait-api`, experimental, `import dev.ryvn.kait.ToolContract`. What a tools module promises about the tools it registers, published by the module and printed by card as a short text.

Explained in [Tools: Tools in a library (experimental)](https://ryvn-dev.github.io/kait/guide/tools/index.md#tools-in-a-library-experimental). Reference: [`ToolContract` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-contract/index.html).

## ToolDecision

Interface in `kait-api`, `import dev.ryvn.kait.ToolDecision`. Allow or deny decision from a tool allow check or restriction.

Explained in [Tools: A write tool](https://ryvn-dev.github.io/kait/guide/tools/index.md#a-write-tool). Reference: [`ToolDecision` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-decision/index.html).

## ToolDeniedException

Class in `kait-api`, `import dev.ryvn.kait.ToolDeniedException`. Tool call denied at the gate and not executed ([KAIT-E114](https://ryvn-dev.github.io/kait/errors/index.md#kait-e114)).

Explained in [Tools: A write tool](https://ryvn-dev.github.io/kait/guide/tools/index.md#a-write-tool). Reference: [`ToolDeniedException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-denied-exception/index.html).

## toolErrorText

Property in `kait-api`, experimental, inside `createAgent { }`. The text the model reads for a tool call that failed, from the tool's name and the failure; null, the default, gives a ToolException's own message, written for the model or naming the arguments' problem, and for any other failure a fixed text with the tool's name and [KAIT-E104](https://ryvn-dev.github.io/kait/errors/index.md#kait-e104), never the exception's message.

Explained in [Tools: When a tool fails](https://ryvn-dev.github.io/kait/guide/tools/index.md#when-a-tool-fails). Reference: [`toolErrorText` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/tool-error-text.html).

## ToolException

Class in `kait-api`, `import dev.ryvn.kait.ToolException`. A tool failed with nothing taking effect, or its arguments could not be parsed ([KAIT-E104](https://ryvn-dev.github.io/kait/errors/index.md#kait-e104)).

Explained in [Tools: When a tool fails](https://ryvn-dev.github.io/kait/guide/tools/index.md#when-a-tool-fails). Reference: [`ToolException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-exception/index.html).

## toolFile

Function in `kait-api`, experimental, `import dev.ryvn.kait.toolFile`. Keeps the file at path for the run this tool handler runs in and returns the part that names it; put the part in the `parts` of the ToolContent the handler returns.

Explained in [Files: Handing a file over](https://ryvn-dev.github.io/kait/guide/files/index.md#handing-a-file-over). Reference: [`toolFile` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/tool-file.html).

## ToolFiles

Class in `kait-api`, experimental, `import dev.ryvn.kait.ToolFiles`. What toolFile hands a file to.

Reference: [`ToolFiles` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-files/index.html).

## ToolLimit

Class in `kait-api`, experimental, `import dev.ryvn.kait.ToolLimit`. A limit on what a tool's calls come to over every run, in every process on one execution store.

Reference: [`ToolLimit` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-limit/index.html).

## ToolMatcher

Function in `kait-middleware`, experimental, `import dev.ryvn.kait.middleware.ToolMatcher`. Decides which tools a search of toolSearchMiddleware finds.

Explained in [Many tools: Match by meaning](https://ryvn-dev.github.io/kait/guide/tool-search/index.md#match-by-meaning). Reference: [`ToolMatcher` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/-tool-matcher/index.html).

## ToolOrigin

Class in `kait-api`, experimental, `import dev.ryvn.kait.ToolOrigin`. Where a tool comes from, as the agent manifest says it for each tool.

Reference: [`ToolOrigin` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-origin/index.html).

## toolOutputLimitMiddleware

Function in `kait-middleware`, `import dev.ryvn.kait.middleware.toolOutputLimitMiddleware`. Caps tool result text at maxChars characters (perTool overrides by tool name; all limits must be positive); error results are always truncated, and the truncation notice can push text past the limit.

Explained in [Go to production: Production controls](https://ryvn-dev.github.io/kait/guide/production/index.md#production-controls). Reference: [`toolOutputLimitMiddleware` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/tool-output-limit-middleware.html).

## ToolOutputOverflow

Class in `kait-middleware`, `import dev.ryvn.kait.middleware.ToolOutputOverflow`. What toolOutputLimitMiddleware does with a read tool's over-limit success output.

Explained in [Limits, retries and middleware: Production middleware](https://ryvn-dev.github.io/kait/production/index.md#production-middleware). Reference: [`ToolOutputOverflow` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/-tool-output-overflow/index.html).

## ToolPort

Interface in `kait-api`, experimental, `import dev.ryvn.kait.ToolPort`. Tool operations a capability calls; denials, failures and unknown write outcomes return error results, whatever the agent's `throwOnToolError`.

Reference: [`ToolPort` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-port/index.html).

## ToolRefusalRecord

Class in `kait-middleware`, experimental, `import dev.ryvn.kait.middleware.ToolRefusalRecord`. One refused tool call as seen by AgentListener.onToolRefused.

Reference: [`ToolRefusalRecord` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/-tool-refusal-record/index.html).

## ToolRefusedBy

Class in `kait-api`, experimental, `import dev.ryvn.kait.ToolRefusedBy`. What refused a tool call before its handler ran, as AgentMiddleware.onToolRefused is told.

Reference: [`ToolRefusedBy` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-refused-by/index.html).

## ToolRestriction

Class in `kait-api`, experimental, `import dev.ryvn.kait.ToolRestriction`. An agent-wide veto check registered with AgentBuilder.restrictTools; it runs only on calls that go through the agent.

Reference: [`ToolRestriction` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-restriction/index.html).

## ToolResult

Class in `kait-api`, `import dev.ryvn.kait.ToolResult`. What a tool call returned, as `wrapToolCall` middleware sees and may rewrite it.

Explained in [Tools: Check a result before the model reads it](https://ryvn-dev.github.io/kait/guide/tools/index.md#check-a-result-before-the-model-reads-it). Reference: [`ToolResult` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-result/index.html).

## ToolRetryPolicy

Interface in `kait-api`, `import dev.ryvn.kait.ToolRetryPolicy`. Whether a failed tool call may be retried.

Explained in [Retry a tool call](https://ryvn-dev.github.io/kait/recipes/retry-a-tool-call/index.md). Reference: [`ToolRetryPolicy` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-retry-policy/index.html).

## tools

Function in `kait-api`, inside `createAgent { }`. Adds tools offered to the model; an agent with no `tools { }` block offers none.

Explained in [Tools](https://ryvn-dev.github.io/kait/guide/tools/index.md). Reference: [`tools` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-agent-builder/tools.html).

## toolSearchMiddleware

Function in `kait-middleware`, experimental, `import dev.ryvn.kait.middleware.toolSearchMiddleware`. Keeps searchable tools out of the model's list until the model finds them with one search tool, name.

Explained in [Many tools](https://ryvn-dev.github.io/kait/guide/tool-search/index.md). Reference: [`toolSearchMiddleware` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/tool-search-middleware.html).

## ToolSpec

Class in `kait-api`, `import dev.ryvn.kait.ToolSpec`. Tool name, description, and JSON schema as sent to the model.

Explained in [Limits, retries and middleware: Advanced: middleware hooks](https://ryvn-dev.github.io/kait/production/index.md#advanced-middleware-hooks). Reference: [`ToolSpec` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-spec/index.html).

## ToolTimeoutBehavior

Class in `kait-middleware`, `import dev.ryvn.kait.middleware.ToolTimeoutBehavior`. What toolTimeoutMiddleware does on timeout.

Explained in [Limits, retries and middleware: Production middleware](https://ryvn-dev.github.io/kait/production/index.md#production-middleware). Reference: [`ToolTimeoutBehavior` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/-tool-timeout-behavior/index.html).

## ToolTimeoutException

Class in `kait-api`, `import dev.ryvn.kait.ToolTimeoutException`. A tool call, or one run of its handler, exceeded its time bound ([KAIT-E113](https://ryvn-dev.github.io/kait/errors/index.md#kait-e113)).

Explained in [Limits, retries and middleware: Production middleware](https://ryvn-dev.github.io/kait/production/index.md#production-middleware). Reference: [`ToolTimeoutException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tool-timeout-exception/index.html).

## toolTimeoutMiddleware

Function in `kait-middleware`, `import dev.ryvn.kait.middleware.toolTimeoutMiddleware`. Bounds each tool call by timeout (perTool overrides by tool name), defaulting to an error result the model can react to; `Duration.INFINITE` sets no bound, and a timeout that is not positive throws IllegalArgumentException.

Explained in [Go to production: Defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults). Reference: [`toolTimeoutMiddleware` in kait-middleware](https://ryvn-dev.github.io/kait/api/kait-middleware/dev.ryvn.kait.middleware/tool-timeout-middleware.html).

## toolWrites

Function in `kait-core`, experimental, `import dev.ryvn.kait.core.toolWrites`. The writes of this run that have a step, with how each ended, in the order of StoredRun.steps.

Explained in [Run a plan: After a restart or a timeout: a write that may have run](https://ryvn-dev.github.io/kait/guide/run-a-plan/index.md#after-a-restart-or-a-timeout-a-write-that-may-have-run). Reference: [`toolWrites` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/tool-writes.html).

## transactionStep

Function in `kait-store-jdbc`, experimental, `import dev.ryvn.kait.store.jdbc.transactionStep`. Makes one change in the database this store is in, and records it in the same transaction, so that the change is there exactly when its record is.

Explained in [Record a write of your own code: A change in your own database](https://ryvn-dev.github.io/kait/guide/record-a-write/index.md#a-change-in-your-own-database). Reference: [`transactionStep` in kait-store-jdbc](https://ryvn-dev.github.io/kait/api/kait-store-jdbc/dev.ryvn.kait.store.jdbc/transaction-step.html).

## transactionStepIn

Function in `kait-store-jdbc`, experimental, `import dev.ryvn.kait.store.jdbc.transactionStepIn`. TransactionStep in a transaction you opened, on its connection.

Explained in [Record a write of your own code: A change in your own database](https://ryvn-dev.github.io/kait/guide/record-a-write/index.md#a-change-in-your-own-database). Reference: [`transactionStepIn` in kait-store-jdbc](https://ryvn-dev.github.io/kait/api/kait-store-jdbc/dev.ryvn.kait.store.jdbc/transaction-step-in.html).

## TransactionSteps

Class in `kait-store-jdbc`, experimental, `import dev.ryvn.kait.store.jdbc.TransactionSteps`. TransactionStep and transactionStepIn on store for Java and for other code that blocks.

Explained in [Search a service on LangChain4j: Repair it](https://ryvn-dev.github.io/kait/guide/langchain4j/index.md#repair-it). Reference: [`TransactionSteps` in kait-store-jdbc](https://ryvn-dev.github.io/kait/api/kait-store-jdbc/dev.ryvn.kait.store.jdbc/-transaction-steps/index.html).

## Turn

Class in `kait-api`, experimental, `import dev.ryvn.kait.Turn`. How a call of Agent.start or Agent.resume ended.

Explained in [Testing: Start and resume a stored run](https://ryvn-dev.github.io/kait/guide/testing/index.md#start-and-resume-a-stored-run). Reference: [`Turn` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-turn/index.html).

## TurnEvent

Interface in `kait-api`, experimental, `import dev.ryvn.kait.TurnEvent`. What one item of Agent.streamTurn and Agent.streamResume is.

Explained in [Approval turns (experimental): What pauses](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#what-pauses). Reference: [`TurnEvent` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-turn-event/index.html).

## TurnOwner

Class in `kait-api`, experimental, `import dev.ryvn.kait.TurnOwner`. Who a turn that can pause belongs to.

Explained in [Approval by a person (experimental): Start, decide, resume](https://ryvn-dev.github.io/kait/guide/approval/index.md#start-decide-resume). Reference: [`TurnOwner` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-turn-owner/index.html).

## turnOwner

Function in `kait-core`, experimental, `import dev.ryvn.kait.core.turnOwner`. The owner the turn of this run was started for, which `resume` takes; null for a turn started without one and for a run that is no turn.

Explained in [Durable steps: Recovering turns](https://ryvn-dev.github.io/kait/durable-steps/index.md#recovering-turns). Reference: [`turnOwner` in kait-core](https://ryvn-dev.github.io/kait/api/kait-core/dev.ryvn.kait.core/turn-owner.html).

## turnOwnerFor

Function in `kait-ktor`, experimental, `import dev.ryvn.kait.ktor.turnOwnerFor`. The owner the turn routes start and resume turns of the authenticated principalId in tenant for, for your own route over the same turns, with turnRunIdFor for the run id.

Explained in [Ktor: Runs that are stored](https://ryvn-dev.github.io/kait/guide/ktor/index.md#runs-that-are-stored). Reference: [`turnOwnerFor` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/turn-owner-for.html).

## turnRunIdFor

Function in `kait-ktor`, experimental, `import dev.ryvn.kait.ktor.turnRunIdFor`. The execution store's run id the turn routes use for runId of principalId in tenant.

Explained in [Ktor: Runs that are stored](https://ryvn-dev.github.io/kait/guide/ktor/index.md#runs-that-are-stored). Reference: [`turnRunIdFor` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/turn-run-id-for.html).

## UnknownContentPart

Class in `kait-api`, `import dev.ryvn.kait.UnknownContentPart`. A content part whose type this code does not know; preserved verbatim.

Explained in [Approval turns (experimental): What is stored](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#what-is-stored). Reference: [`UnknownContentPart` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-unknown-content-part/index.html).

## UnknownToolOutcomeException

Class in `kait-api`, `import dev.ryvn.kait.UnknownToolOutcomeException`. A write tool, or the block of a `durableStep`, may have taken effect, but no confirmed result arrived ([KAIT-E123](https://ryvn-dev.github.io/kait/errors/index.md#kait-e123)).

Explained in [Durable steps: What it guarantees](https://ryvn-dev.github.io/kait/durable-steps/index.md#what-it-guarantees). Reference: [`UnknownToolOutcomeException` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-unknown-tool-outcome-exception/index.html).

## UnknownWhy

Interface in `kait-api`, experimental, `import dev.ryvn.kait.UnknownWhy`. Why it is not known whether a write took effect.

Explained in [File tools: When a write has no known end](https://ryvn-dev.github.io/kait/guide/file-tools/index.md#when-a-write-has-no-known-end). Reference: [`UnknownWhy` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-unknown-why/index.html).

## Usage

Class in `kait-api`, `import dev.ryvn.kait.Usage`. Token counts for one or more model calls; both default to 0.

Explained in [Limits, retries and middleware: What a call returns](https://ryvn-dev.github.io/kait/production/index.md#what-a-call-returns). Reference: [`Usage` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-usage/index.html).

## UserInput

Class in `kait-api`, experimental, `import dev.ryvn.kait.UserInput`. What a user sends in one message when it is more than text.

Explained in [Files: Sending files with a message](https://ryvn-dev.github.io/kait/guide/files/index.md#sending-files-with-a-message). Reference: [`UserInput` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-user-input/index.html).

## VerifyEffects

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.VerifyEffects`. verifyEffects for a test in Java.

Explained in [Use Kait with a coding agent: One prompt to paste](https://ryvn-dev.github.io/kait/guide/coding-agents/index.md#one-prompt-to-paste). Reference: [`VerifyEffects` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-verify-effects/index.html).

## verifyEffects

Function in `kait-test`, experimental, `import dev.ryvn.kait.test.verifyEffects`. Searches for a history in which your service writes twice, or tells a caller something wrong because it was stopped or a commit failed.

Explained in [Search for a history that writes twice: Stop a service at each commit](https://ryvn-dev.github.io/kait/guide/verify/index.md#stop-a-service-at-each-commit). Reference: [`verifyEffects` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/verify-effects.html).

## verifyWrites

Function in `kait-test`, experimental, `import dev.ryvn.kait.test.verifyWrites`. Searches for a history that makes your application write twice, drop a write, or report one wrongly.

Explained in [Search for a history that writes twice](https://ryvn-dev.github.io/kait/guide/verify/index.md). Reference: [`verifyWrites` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/verify-writes.html).

## VersionedConversation

Class in `kait-api`, experimental, `import dev.ryvn.kait.VersionedConversation`. Messages of one conversation and the version they were stored at.

Explained in [Conversation and execution stores: Conflicts](https://ryvn-dev.github.io/kait/stores/index.md#conflicts). Reference: [`VersionedConversation` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-versioned-conversation/index.html).

## withBudget

Function in `kait-api`, `import dev.ryvn.kait.withBudget`. Soft ceiling shared by every invoke inside block, including parallel children and nested scopes (both limits apply).

Explained in [Limits, retries and middleware: Production middleware](https://ryvn-dev.github.io/kait/production/index.md#production-middleware). Reference: [`withBudget` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/with-budget.html).

## withoutWrites

Function in `kait-api`, experimental, `import dev.ryvn.kait.withoutWrites`. Experimental runtime seam, not for applications.

Reference: [`withoutWrites` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/without-writes.html).

## withPagesWithoutText

Function in `kait-rag-pdf`, experimental, `import dev.ryvn.kait.rag.pdf.withPagesWithoutText`. This index, with a report of the pages it could not look at.

Reference: [`withPagesWithoutText` in kait-rag-pdf](https://ryvn-dev.github.io/kait/api/kait-rag-pdf/dev.ryvn.kait.rag.pdf/with-pages-without-text.html).

## writeAgentSse

Function in `kait-ktor`, experimental, `import dev.ryvn.kait.ktor.writeAgentSse`. Writes flow as SSE (`token`, `tool_started`, `tool_finished`, `custom`, `completed`, a terminal `error` event on flow failure, heartbeats when heartbeatInterval is positive, null disables them); write is called serially, whatever it throws and cancellation propagate, and tool payloads stay hidden unless exposeToolPayloads.

Explained in [Ktor: Writing your own route](https://ryvn-dev.github.io/kait/guide/ktor/index.md#writing-your-own-route). Reference: [`writeAgentSse` in kait-ktor](https://ryvn-dev.github.io/kait/api/kait-ktor/dev.ryvn.kait.ktor/write-agent-sse.html).

## WriteCallRecorder

Class in `kait-api`, experimental, `import dev.ryvn.kait.WriteCallRecorder`. Told each time the handler of a write tool is about to run in the coroutines under it, with the tool's name and the idempotency key it gets, by the runtime and by asUnmanagedPort.

Explained in [Tools: A write tool](https://ryvn-dev.github.io/kait/guide/tools/index.md#a-write-tool). Reference: [`WriteCallRecorder` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-write-call-recorder/index.html).

## WriteOutcome

Interface in `kait-api`, experimental, `import dev.ryvn.kait.WriteOutcome`. What one recorded write came to, as a value rather than an exception, so that the text for a model or a customer never is the text of an error.

Explained in [Record a write of your own code: Search it for a history that writes twice](https://ryvn-dev.github.io/kait/guide/record-a-write/index.md#search-it-for-a-history-that-writes-twice). Reference: [`WriteOutcome` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-write-outcome/index.html).

## WriteRepeat

Interface in `kait-api`, `import dev.ryvn.kait.WriteRepeat`. What a repeated call of a write tool with no `idempotencyKey` function is, passed as `repeat` to the `writeTool` and `externalTool` overloads that take it in place of the key function.

Explained in [Limits, retries and middleware: When a write can run twice](https://ryvn-dev.github.io/kait/production/index.md#when-a-write-can-run-twice). Reference: [`WriteRepeat` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-write-repeat/index.html).

## WriteRequest

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.WriteRequest`. One call of a write tool, for assertSameWriteKey.

Reference: [`WriteRequest` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-write-request/index.html).

## WriteScenario

Class in `kait-test`, experimental, `import dev.ryvn.kait.test.WriteScenario`. The scenario of verifyWrites.

Reference: [`WriteScenario` in kait-test](https://ryvn-dev.github.io/kait/api/kait-test/dev.ryvn.kait.test/-write-scenario/index.html).

## writeTool

Function in `kait-api`, inside `tools { }`. Gives the model a tool that changes something, such as placing an order.

Explained in [Tools: A write tool](https://ryvn-dev.github.io/kait/guide/tools/index.md#a-write-tool). Reference: [`writeTool` in kait-api](https://ryvn-dev.github.io/kait/api/kait-api/dev.ryvn.kait/-tools-builder/write-tool.html).
