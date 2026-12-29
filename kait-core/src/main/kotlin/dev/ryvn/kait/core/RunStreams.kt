@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentEventStamper
import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Tool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/** The agent's runs of [loop] as a stream of events, each stamped with the run's id and delivered in order. */
internal class RunStreams<C>(
    private val loop: RunLoop<C>,
    private val toolsByName: Map<String, Tool>,
) {
    /** Streams one run under the id [newRunId] gives, with what [input] gives for that id, or the run of [turn]. */
    fun streamRun(
        input: suspend (runId: String) -> RunInput,
        conversationId: String?,
        context: C,
        newRunId: () -> String,
        turn: StreamedTurn? = null,
        onResult: ((AgentResult) -> Unit)? = null,
    ): Flow<AgentEvent> = flow {
        val deadline = currentCoroutineContext()[RunDeadline]
        var held: DisposableHandle? = null
        try {
            coroutineScope {
                val events = Channel<StreamDelivery>(Channel.BUFFERED)
                val producerFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
                val streamRunId = newRunId()
                val stamper = AgentEventStamper(streamRunId)

                /** Sends the events [stamps] numbers, in order; a write of [tools] starts once the collector took its start. */
                fun sender(stamps: AgentEventStamper, tools: Map<String, Tool>): suspend (AgentEvent) -> Unit = { event ->
                    val startsWrite = event is AgentEvent.ToolStarted && tools[event.name]?.writes == true
                    val taken = if (startsWrite) CompletableDeferred<Unit>() else null
                    events.send(StreamDelivery(stamps.stamp(event), taken))
                    taken?.await()
                }
                val producer = launch {
                    try {
                        val run: suspend (RunInput, String?, TurnSession?) -> AgentResult = { given, conversation, session ->
                            loop.run(
                                given,
                                conversation,
                                context,
                                structured = null,
                                emit = sender(stamper, toolsByName),
                                runIdOverride = streamRunId,
                                holdsDeadline = false,
                                turn = session,
                            )
                        }
                        // A turn is opened here, in the coroutine that runs it, under its run's lease when it has one.
                        val result = if (turn == null) {
                            run(input(streamRunId), conversationId, null)
                        } else {
                            turn.lease {
                                val (session, given) = turn.open()
                                turn.session = session
                                // Each child run's events go out in the same stream, under its own run id and numbers.
                                session.childEvents = ChildEvents { runId, tools -> sender(AgentEventStamper(runId), tools) }
                                run(given.first, given.second, session)
                            }
                        }
                        onResult?.invoke(result)
                        events.send(
                            StreamDelivery(
                                stamper.stamp(AgentEvent.Completed(result.text, result.usage, result.finishReason)),
                                taken = null,
                            ),
                        )
                    } catch (e: Throwable) {
                        producerFailure.set(e)
                    } finally {
                        events.close()
                    }
                }
                held = deadline?.hold { cause, _ -> producer.cancel(cause) }
                try {
                    for (delivery in events) {
                        emit(delivery.event)
                        delivery.taken?.complete(Unit)
                    }
                } catch (e: Throwable) {
                    producer.cancel()
                    // Nobody takes another event, so a call that reports its end while it is cancelled never waits.
                    events.cancel()
                    throw e
                }
                producer.join()
                producerFailure.get()?.let { failure ->
                    throw if (failure is TimeoutCancellationException && deadline != null) {
                        deadline.timedOut(failure)
                    } else {
                        failure
                    }
                }
            }
        } finally {
            held?.dispose()
        }
    }
}

/**
 * A turn a stream runs: [open] starts or loads its session, with the message and conversation it runs with, and
 * [lease] runs the turn under its run's lease when it has one. [session] is the session once opened.
 */
internal class StreamedTurn(
    val lease: suspend (suspend () -> AgentResult) -> AgentResult,
    val open: suspend () -> Pair<TurnSession, Pair<RunInput, String?>>,
) {
    @Volatile
    var session: TurnSession? = null
}

/** Where the events of a streamed turn's child runs go: [of] is what the child run of an id with these tools sends to. */
internal fun interface ChildEvents {
    fun of(runId: String, tools: Map<String, Tool>): suspend (AgentEvent) -> Unit
}

/**
 * One streamed event on its way to the collector. A write's [AgentEvent.ToolStarted] carries [taken], completed once
 * the collector's emit returned, and its handler waits for it: a write the collector never saw start never starts.
 */
private class StreamDelivery(val event: AgentEvent, val taken: CompletableDeferred<Unit>?)
