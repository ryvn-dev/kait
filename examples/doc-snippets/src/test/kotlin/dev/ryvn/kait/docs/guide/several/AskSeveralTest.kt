@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.several

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.runScope
import dev.ryvn.kait.strategies.Keep
import dev.ryvn.kait.strategies.readChildren
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

// region ask-all
suspend fun askAll(reviewers: Map<String, SimpleAgent>, question: String): Map<String, String> = coroutineScope {
    reviewers.map { (name, reviewer) -> async { name to reviewer.invoke(question).text } }.awaitAll().toMap()
}
// endregion

// region keep-first
suspend fun askAndKeepFirst(n: Int, reviewers: Map<String, SimpleAgent>, question: String): Map<String, String> = coroutineScope {
    val answers = Channel<Pair<String, String>>(reviewers.size)
    val asked = reviewers.map { (name, reviewer) -> launch { answers.send(name to reviewer.invoke(question).text) } }
    val kept = List(n) { answers.receive() }
    asked.forEach { it.cancel() }
    kept.toMap()
}
// endregion

// region stored
suspend fun reviewAndFile(
    desk: SimpleAgent,
    store: ExecutionStore,
    legal: SimpleAgent,
    finance: SimpleAgent,
    security: SimpleAgent,
    file: suspend (key: String, reviews: String) -> String,
): String = desk.runScope(store, "contract-7") {
    val question = "May we sign contract 7?"
    val reviews = readChildren<String>(
        "reviews", 1, boundTo = question,
        "legal" to { legal.invoke(question).text },
        "finance" to { finance.invoke(question).text },
        "security" to { security.invoke(question).text },
        keep = Keep.first(2),
        timeout = 60.seconds,
    )
    val text = reviews.entries.joinToString("\n") { (reviewer, answer) -> "$reviewer: $answer" }
    durableStep<String>("file", 1, boundTo = text) { file("contract-7", text) }
}
// endregion

class AskSeveralTest {
    private fun reviewer(answer: String): SimpleAgent = createAgent { model = FakeModel.scripted(answer) }

    @Test
    fun `every reviewer is asked and all answers come back by name`() = runBlocking<Unit> {
        val answers = askAll(mapOf("legal" to reviewer("yes"), "finance" to reviewer("no")), "May we sign contract 7?")

        assertEquals(mapOf("legal" to "yes", "finance" to "no"), answers)
    }

    @Test
    fun `the first two answers are kept`() = runBlocking<Unit> {
        val reviewers = mapOf("legal" to reviewer("yes"), "finance" to reviewer("no"), "security" to reviewer("yes"))

        val answers = askAndKeepFirst(2, reviewers, "May we sign contract 7?")

        assertEquals(2, answers.size)
        assertEquals(answers, reviewers.keys.filter { it in answers }.associateWith { if (it == "finance") "no" else "yes" })
    }

    @Test
    fun `the stored form files the same reviews on a second entry and asks nobody again`() = runBlocking<Unit> {
        val store = InMemoryExecutionStore()
        val desk = reviewer("unused")
        val filed = mutableListOf<String>()
        val file: suspend (String, String) -> String = { key, reviews -> filed += reviews; "filed $key" }

        val first = reviewAndFile(desk, store, reviewer("yes"), reviewer("no"), reviewer("yes"), file)
        val asksAgain = createAgent { model = FakeModel.scripted() }
        val second = reviewAndFile(desk, store, asksAgain, asksAgain, asksAgain, file)

        assertEquals("filed contract-7", first)
        assertEquals(first, second)
        assertEquals(1, filed.size)
        assertEquals(2, filed.single().lines().size)
    }
}
