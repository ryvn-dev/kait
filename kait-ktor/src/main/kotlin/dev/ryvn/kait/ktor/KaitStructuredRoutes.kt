@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StructuredOutput
import dev.ryvn.kait.StructuredResult
import dev.ryvn.kait.Usage
import dev.ryvn.kait.invokeStructuredOutput
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Experimental: serves [agent] at `POST [path]`, which answers with one value of the type [output] describes, checked
 * by its validator, in `{"value": ..., "runId": "...", "usage": {...}}`; `usage` is absent when the run recorded no
 * tokens. The request is the chat request, `{"message": "...", "conversationId": "..."}`, and the server alone picks
 * [output]. A reply that stays invalid after the agent's repairs is 502 `structured_output` (KAIT-E105) with no model
 * text in the body; other failures answer as the chat route does, and every answer is `Cache-Control: no-store`.
 * Throws KaitConfigurationException (KAIT-E226) at registration when the plugin or principal resolver is missing or
 * [path] is invalid.
 */
@ExperimentalKaitApi
public fun <T> Route.kaitStructuredOutput(
    agent: SimpleAgent,
    output: StructuredOutput<T>,
    path: String = "/structured-output",
) {
    kaitStructuredOutput(agent, output, context = { }, path = path)
}

/**
 * Experimental: [kaitStructuredOutput] for a typed-context [agent], resolving its [context] once per accepted request;
 * a [context] that throws answers 500 `internal_error` and the agent does not run.
 */
@ExperimentalKaitApi
public fun <C, T> Route.kaitStructuredOutput(
    agent: Agent<C>,
    output: StructuredOutput<T>,
    context: suspend (ApplicationCall) -> C,
    path: String = "/structured-output",
) {
    val runtime = kaitRuntime("kaitStructuredOutput")
    requirePrincipalResolver(runtime, "kaitStructuredOutput", path)
    val base = normalizePath(path, "kaitStructuredOutput", "/structured-output")
    post(base.ifEmpty { "/" }) {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        if (requireJsonBody(call)) handleStructuredOutput(call, runtime, agent, output, context)
    }
}

private suspend fun <C, T> handleStructuredOutput(
    call: ApplicationCall,
    runtime: KaitRuntime,
    agent: Agent<C>,
    output: StructuredOutput<T>,
    context: suspend (ApplicationCall) -> C,
) {
    val prepared = when (val prepared = prepare(call, runtime)) {
        is Rejected -> return call.respondError(prepared.status, prepared.error)
        is Prepared.Ready -> prepared
    }
    val runContext = try {
        resolved("context") { context(call) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return call.respondFailure(e, HttpStatusCode.InternalServerError, internalError())
    }
    val writes = WritesInRequest()
    val body = try {
        val result = withContext(writes.recorder) {
            agent.invokeStructuredOutput(prepared.request.message, runContext, output, prepared.conversationId)
        }
        structuredOutputBody(output, result)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val (status, error) = kaitHttpError(e, afterWrite = writes.called)
        return call.respondFailure(e, status, error)
    }
    currentCoroutineContext().ensureActive()
    call.respondText(body, ContentType.Application.Json, HttpStatusCode.OK)
}

private fun <T> structuredOutputBody(output: StructuredOutput<T>, result: StructuredResult<T>): String =
    buildJsonObject {
        put("value", kaitJson.encodeToJsonElement(output.serializer, result.value))
        put("runId", result.runId)
        result.usage.recordedOrNull()?.let { put("usage", kaitJson.encodeToJsonElement(Usage.serializer(), it)) }
    }.toString()
