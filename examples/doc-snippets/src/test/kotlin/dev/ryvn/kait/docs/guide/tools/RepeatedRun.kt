@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.tools

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.WriteCallRecorder
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentLinkedQueue

suspend fun answerWithOneRepeat(agent: SimpleAgent, message: String): String {
    // region write-called
    val writes = ConcurrentLinkedQueue<String>()
    val recorder = WriteCallRecorder { toolName, idempotencyKey -> writes += "$toolName ($idempotencyKey)" }
    return try {
        withContext(recorder) { agent.invoke(message).text }
    } catch (e: KaitException) {
        if (writes.isNotEmpty()) throw IllegalStateException("Not repeated, it called $writes: ask that system first.", e)
        agent.invoke(message).text // no write was called, so the repeat repeats none
    }
    // endregion
}
