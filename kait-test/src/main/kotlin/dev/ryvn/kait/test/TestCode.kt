package dev.ryvn.kait.test

/** How a report writes what its reader has to put into the test, so that it compiles there: in Kotlin or in Java. */
internal interface TestCode {
    /** What builds the application, in the words of a sentence. */
    val app: String
    val appCall: String
    val recover: String
    val restart: String
    val restartReturning: String

    /** An application on a database that the search can stop it at. */
    val appOnDatabase: String
    val wrappedCall: String
    val invariant: String
    val keyLifetime: String

    /** What to pass as the lifetime of a key. */
    val lifetimes: String
    val expectFailure: String

    /** A first call for a test that calls [entry]. */
    fun firstCall(entry: String): String

    fun replay(history: String): String

    /** How to add the replay of [history] to a test that calls [entry]. */
    fun addReplay(history: String, entry: String): String

    /** How to say in the scenario that a caller of [call] who is told [repeat] after a stop is told the same as without one. */
    fun sameAnswer(call: String, repeat: String): String
}

/** [text] between double quotes, as both languages write it but for a dollar sign. */
private fun literal(text: String): String =
    "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""

/** Whether an answer is [repeat], as the source of a test; of a long one its beginning. */
private fun condition(repeat: String, equal: (String) -> String): String =
    if (repeat.length <= LONGEST_LITERAL) equal(literal(repeat)) else "repeat.startsWith(${literal(repeat.take(LONGEST_LITERAL))})"

private const val LONGEST_LITERAL = 80

/** For a test that calls [verifyWrites] or [verifyEffects]. */
internal object KotlinTestCode : TestCode {
    override val app = "the app block"
    override val appCall = "app { }"
    override val recover = "recover { }"
    override val restart = "restart { }"
    override val restartReturning = "restart { ... }"
    override val appOnDatabase = "app = { BookingDesk(stopping(kept { newDatabase() })) }"
    override val wrappedCall = "system.actBlocking(\"refund o1 50\") { payments.refund(\"o1\", 50) }"
    override val invariant = "invariant(\"...\") { }"
    override val keyLifetime = "keyLifetime = 24.hours"
    override val lifetimes = "24.hours, Duration.INFINITE when it keeps a key for ever"
    override val expectFailure = "put assertFailsWith into its block"

    override fun firstCall(entry: String): String = "$entry(...) { call(\"request\") { it.request(\"p1\") } }"

    override fun replay(history: String): String = "replay = listOf(\"$history\")"

    override fun addReplay(history: String, entry: String): String = "Add  ${replay(history)}  to $entry(...)"

    override fun sameAnswer(call: String, repeat: String): String =
        "sameAnswer(\"$call\") { _, repeat -> ${condition(repeat) { "repeat == $it" }.replace("$", "\\$")} }"
}

/** For a test that calls [VerifyEffects]. */
internal object JavaTestCode : TestCode {
    override val app = "the lambda of VerifyEffects.of"
    override val appCall = "VerifyEffects.of(...)"
    override val recover = "recover(...)"
    override val restart = "restart(...)"
    override val restartReturning = ".restart(process -> ...)"
    override val appOnDatabase = "VerifyEffects.of(process -> new BookingDesk(process.stopping(process.kept(() -> newDatabase()))))"
    override val wrappedCall = "process.getSystem().actBlocking(\"refund o1 50\", () -> payments.refund(\"o1\", 50))"
    override val invariant = ".invariant(\"...\", (process, service) -> { })"
    override val keyLifetime = ".keyLifetime(Duration.ofHours(24))"
    override val lifetimes = "Duration.ofHours(24)"
    override val expectFailure = "put assertThrows into its lambda"

    override fun firstCall(entry: String): String = ".call(\"request\", service -> service.request(\"p1\"))"

    override fun replay(history: String): String = ".replay(\"$history\")"

    override fun addReplay(history: String, entry: String): String = "Add  ${replay(history)}  before .run()"

    override fun sameAnswer(call: String, repeat: String): String =
        ".sameAnswer(\"$call\", (first, repeat) -> ${condition(repeat) { "repeat.equals($it)" }})"
}
