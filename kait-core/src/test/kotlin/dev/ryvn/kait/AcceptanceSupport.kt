package dev.ryvn.kait

/**
 * Stands in for the When step of an acceptance test whose API does not exist yet.
 * It fails, so removing the test's @Ignore without writing the step cannot pass.
 */
internal fun missingRuntime(piece: String) {
    throw AssertionError("Not expressible yet: $piece. Write this step against the new API, then remove this call and the @Ignore.")
}
