package dev.ryvn.kait

import kotlinx.coroutines.CancellationException

/**
 * Experimental runtime seam, not for applications: what a failure leaves of a turn, said once for the runtime that
 * keeps the turn, the routes that tell a client about it and the stores that summarize its record.
 *
 * It judges by the failure alone. A store that fails with an exception of a type of its own keeps the turn too, which
 * only the runtime that called the store can tell.
 */
@ExperimentalKaitApi
public object FailureRules {
    /**
     * True for a provider failure the same request may get past when it is sent again: the provider's own answer
     * ([ProviderException.shouldRetry]) when it gave one, else a rate limit, or a provider error with no status, 408, 409,
     * or one of 500 or more. False for every failure that is not a provider's.
     */
    public fun transient(error: Throwable): Boolean =
        (error as? ProviderException)?.shouldRetry ?: canPass(error)

    /**
     * True when a turn that failed with [error] keeps its state, for a resume, a reconciler or the application: a
     * cancellation or timeout, a refused store change (KAIT-E126), a store that failed (KAIT-E143), a write whose outcome
     * is unknown (KAIT-E123), a conversation that moved on (KAIT-E124) or could not be saved (KAIT-E106), a read
     * step whose end the store did not take (KAIT-E147), a [transient] provider failure or one that would be had the
     * provider not said to leave it for now, and a provider's refusal of the credentials (401 or 403), which a resume
     * gets past once they are fixed. Any other failure finishes the turn.
     *
     * Keeping a turn does not say that a resume succeeds: see [resumeMayPass].
     */
    public fun keepsTurn(error: Throwable): Boolean =
        error is CancellationException || error is KaitTimeoutException || error is ExecutionConflictException ||
            error is StoreConnectionException || error is UnknownToolOutcomeException ||
            error is ConversationVersionConflictException || error is CheckpointException ||
            error is ReadStepNotStoredException || transient(error) || canPass(error) || credentialsRefused(error)

    /**
     * True when running a failed run again, with nothing else done first, may get past the failure recorded as [code]: a
     * `KAIT-E` code, `CANCELLED` or `TIMEOUT`.
     *
     * It answers another question than [keepsTurn]. A turn kept after KAIT-E106, KAIT-E123 or KAIT-E124 waits for
     * someone to check, reconcile or send again, so this is false. A run scope whose tool timed out (KAIT-E113) or whose
     * provider refused the request (KAIT-E301) may pass on another try, so this is true, though such a failure can finish
     * a turn. A code has no HTTP status, so every KAIT-E301 counts alike.
     */
    public fun resumeMayPass(code: String): Boolean = code in passableCodes

    private val passableCodes: Set<String> =
        setOf(
            "CANCELLED", "TIMEOUT", "KAIT-E103", "KAIT-E113", "KAIT-E126", "KAIT-E130", "KAIT-E143", "KAIT-E147", "KAIT-E301", "KAIT-E302",
        )

    /** [transient] by the status alone, and a 429 the provider said not to retry now. */
    private fun canPass(error: Throwable): Boolean =
        error is RateLimitException ||
            (error is ProviderException && error.statusCode.let { it == null || it == 408 || it == 409 || it >= 500 }) ||
            (error is ProviderException && error.statusCode == 429 && error.shouldRetry == false)

    private fun credentialsRefused(error: Throwable): Boolean =
        error is ProviderException && (error.statusCode == 401 || error.statusCode == 403)
}
