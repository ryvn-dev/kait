package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.WriteOutcome
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializerOrNull
import java.sql.Connection
import java.sql.SQLException
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Experimental: [transactionStep] and [transactionStepIn] on [store] for Java and for other code that blocks. From Kotlin, call
 * those functions.
 *
 * ```java
 * var steps = new TransactionSteps(store);
 * WriteOutcome<String> outcome = steps.step(
 *     "refund-42", "refund", "1900 cents",
 *     connection -> insertRefund(connection, "42", 1900));
 * ```
 *
 * The answer of a change is a string. For another one pass its class before the change: a boxed number, `Boolean`, or a class
 * with a serializer of Kotlin. It is stored as those functions store it, so Java and Kotlin find each other's changes.
 *
 * What a change may throw, [SQLException] and [ToolException], is what the calls here declare. Kait's own errors, such as
 * KAIT-E257, are not declared.
 */
@ExperimentalKaitApi
public class TransactionSteps(private val store: JdbcExecutionStore) {
    /** The code that makes a change. */
    @ExperimentalKaitApi
    public fun interface Change<out T> {
        /**
         * Changes rows through [connection], and nothing else, and returns what a repeated call is told; that is never null.
         * Throw [ToolException] when the change is not to be made.
         */
        @Throws(SQLException::class, ToolException::class)
        public fun change(connection: Connection): T
    }

    /**
     * Experimental: [transactionStep] for code that blocks: Kait opens the transaction, gives its connection to [change] and commits.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * [runId] is the id of the business operation, never of a request or a tool call; [boundTo] says what the change is about.
     * A [ToolException] of [change] makes the outcome [WriteOutcome.NotDone]; an [SQLException] is thrown, and nothing is stored.
     * [change] runs on another thread than the caller's. An interrupt of the calling thread ends the call with
     * [InterruptedException]: the change is there with its record or not at all, and the next call finds out.
     */
    @Throws(SQLException::class, InterruptedException::class)
    public fun step(runId: String, id: String, boundTo: String, change: Change<String>): WriteOutcome<String> =
        step(runId, id, boundTo, String::class.java, change)

    /**
     * Experimental: [step] whose answer is of the class [type], such as `Integer.class`.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     */
    @Throws(SQLException::class, InterruptedException::class)
    public fun <T : Any> step(runId: String, id: String, boundTo: String, type: Class<T>, change: Change<T>): WriteOutcome<T> {
        val serializer = serializerOf(type)
        return runBlocking(leaseOnThread.get() ?: EmptyCoroutineContext) {
            store.transactionStep(runId, id, boundTo, serializer, answering(id, change))
        }
    }

    /**
     * Experimental: [transactionStepIn] for Java: the change and its record in the transaction you opened on [connection].
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * [change] runs on the thread that calls. You commit, and [WriteOutcome.Done] is true once you did; roll back after every
     * exception. When your own commit throws, the change may be stored all the same: do not report a failure, and make the same
     * call again in a new transaction. [runId], [id] and [boundTo] mean what they mean for [step].
     */
    @Throws(SQLException::class, ToolException::class)
    public fun stepIn(connection: Connection, runId: String, id: String, boundTo: String, change: Change<String>): WriteOutcome<String> =
        stepIn(connection, runId, id, boundTo, String::class.java, change)

    /**
     * Experimental: [stepIn] whose answer is of the class [type], such as `Integer.class`.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     */
    @Throws(SQLException::class, ToolException::class)
    public fun <T : Any> stepIn(
        connection: Connection,
        runId: String,
        id: String,
        boundTo: String,
        type: Class<T>,
        change: Change<T>,
    ): WriteOutcome<T> = store.transactionStepIn(connection, runId, id, boundTo, serializerOf(type), answering(id, change))

    private fun <T : Any> answering(id: String, change: Change<T?>): (Connection) -> T = { connection ->
        checkNotNull(change.change(connection)) {
            "The change of step '$id' returned null, so there is nothing to tell a repeated call and nothing is stored. Return an " +
                "answer, such as \"done\"."
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> serializerOf(type: Class<T>): KSerializer<T> = requireNotNull(serializerOrNull(type)) {
        "Answers of ${type.name} cannot be stored. Pass String.class, a boxed number or Boolean.class, or a class of Kotlin that is " +
            "@Serializable; or let the change return a string with JSON in it, without a class. Nothing ran."
    } as KSerializer<T>
}
