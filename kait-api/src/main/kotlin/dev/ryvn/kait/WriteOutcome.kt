package dev.ryvn.kait

import java.time.Instant
import java.util.function.Function

/**
 * Experimental: what one recorded write came to, as a value rather than an exception, so that the text for a model or a
 * customer never is the text of an error. `recordedWrite` in kait-core returns it. Handle all three cases: one that is
 * [Unknown] is neither done nor failed.
 */
@ExperimentalKaitApi
public sealed interface WriteOutcome<out T> {
    /**
     * Experimental: reads the outcome in Java, with a function for each case, and returns what the one that fits returns:
     *
     * ```java
     * return outcome.fold(done -> done.getValue(), notDone -> notDone.getForTheModel(), unknown -> unknown.getForTheModel());
     * ```
     *
     * From Java 21 a `switch` over the three cases does the same and needs no `default`. From Kotlin, use `when`.
     */
    public fun <R> fold(
        done: Function<in Done<T>, out R>,
        notDone: Function<in NotDone, out R>,
        unknown: Function<in Unknown, out R>,
    ): R = when (this) {
        is Done -> done.apply(this)
        is NotDone -> notDone.apply(this)
        is Unknown -> unknown.apply(this)
    }

    /** The write took effect, and the store holds its answer: a later call with the same ids gets it without writing. */
    @ExperimentalKaitApi
    public class Done<out T>(
        /** What the write returned, or what the other system said of it when it was asked. */
        public val value: T,
        /** True when an earlier call made the write and this one only got its answer. */
        public val repeated: Boolean,
    ) : WriteOutcome<T> {
        override fun equals(other: Any?): Boolean = other is Done<*> && value == other.value && repeated == other.repeated

        override fun hashCode(): Int = listOf(value, repeated).hashCode()

        override fun toString(): String = "Done(value=$value, repeated=$repeated)"
    }

    /**
     * Nothing took effect in this call: the write said so with a [ToolException], or the ids belong to other work, so that
     * it did not run. After a [ToolException] a later call with the same ids tries again.
     */
    @ExperimentalKaitApi
    public class NotDone(
        /** Why, for a developer or a log. */
        public val reason: String,
        /** A sentence a model may read as the result of its call. */
        public val forTheModel: String,
    ) : WriteOutcome<Nothing> {
        override fun equals(other: Any?): Boolean = other is NotDone && reason == other.reason && forTheModel == other.forTheModel

        override fun hashCode(): Int = listOf(reason, forTheModel).hashCode()

        override fun toString(): String = "NotDone(reason=$reason)"
    }

    /**
     * The write began, and nobody can say yet whether it took effect. Do not make it again, under this key or another one:
     * ask the other system by [key], and record what it says.
     *
     * What Kait itself refuses until then depends on who made the write. `recordedWrite` and `transactionStep` do not make it
     * again under the same ids, and a resume does not run its step again. A turn of `start` does not send it when its model
     * makes the same call at a later step, or when it is open under the same key of the tool's own key function, from an
     * earlier step or in another run; one that a person approved is sent. A write of `invoke` or `stream` is kept nowhere, so
     * the model can have it made again.
     */
    @ExperimentalKaitApi
    public class Unknown(
        /** The idempotency key the write was sent with. */
        public val key: String,
        /** Why it is not known. */
        public val why: UnknownWhy,
        /**
         * When the write began, on the store's time; null when it had not begun, as while another worker is about to, and
         * when the store cannot say.
         */
        public val since: Instant?,
        /**
         * Until when, on the store's time, the worker that started this write may still be making it; null when no such time is
         * known. That it was not done can be known only after it.
         */
        public val leaseUntil: Instant?,
        /** A sentence a model may read as the result of its call, with what to do next. It holds no key and no code. */
        public val forTheModel: String = UNKNOWN_FOR_THE_MODEL,
    ) : WriteOutcome<Nothing> {
        override fun equals(other: Any?): Boolean = other is Unknown && key == other.key && why == other.why &&
            since == other.since && leaseUntil == other.leaseUntil && forTheModel == other.forTheModel

        override fun hashCode(): Int = listOf(key, why, since, leaseUntil, forTheModel).hashCode()

        override fun toString(): String = "Unknown(key=$key, why=$why, since=$since, leaseUntil=$leaseUntil)"
    }
}

/**
 * What a model reads of a write whose outcome is not known, whatever ran it. Only the application can settle the write, so
 * the sentence asks the model for what a model can do.
 */
internal const val UNKNOWN_FOR_THE_MODEL: String =
    "It is not known whether this was done: it may have taken effect, or it may not. Do not do it again. " +
        "Tell the user that it is not known whether it was done, and that it has to be checked. " +
        "Do not say that it was processed or started."

/** Experimental: why it is not known whether a write took effect. */
@ExperimentalKaitApi
public sealed interface UnknownWhy {
    /** The write gave no answer, and nothing here asked the other system. A store keeps no more than this of an earlier check. */
    @ExperimentalKaitApi
    public data object NoCheck : UnknownWhy

    /**
     * The other system was asked and knows nothing of the write. That does not say that it did not happen: a request can
     * still be on its way.
     */
    @ExperimentalKaitApi
    public data object NothingFound : UnknownWhy

    /** The question to the other system failed itself, or what it answered could not be recorded. */
    @ExperimentalKaitApi
    public class CheckFailed(
        /** What went wrong, with the message of the failure. */
        public val message: String,
    ) : UnknownWhy {
        override fun equals(other: Any?): Boolean = other is CheckFailed && message == other.message

        override fun hashCode(): Int = message.hashCode()

        override fun toString(): String = "CheckFailed(message=$message)"
    }

    /** Another call may be making the write now, so the other system was not asked. */
    @ExperimentalKaitApi
    public data object StillRunning : UnknownWhy
}
