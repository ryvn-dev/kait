package dev.ryvn.kait.strategies

import dev.ryvn.kait.ExperimentalKaitApi

/** Experimental: which answers [readChildren] keeps, and so when it returns. */
@ExperimentalKaitApi
public sealed class Keep {
    /** Every answer: the first branch that fails ends the call. */
    public object All : Keep() {
        override fun toString(): String = "Keep.All"
    }

    internal class First(val n: Int) : Keep() {
        override fun equals(other: Any?): Boolean = other is First && n == other.n

        override fun hashCode(): Int = n

        override fun toString(): String = "Keep.first($n)"
    }

    internal class AtLeast(val n: Int) : Keep() {
        override fun equals(other: Any?): Boolean = other is AtLeast && n == other.n

        override fun hashCode(): Int = -n

        override fun toString(): String = "Keep.atLeast($n)"
    }

    /** Makes a [Keep] that is satisfied by some of the answers. */
    public companion object {
        /** The first [n] answers to arrive; the other branches are cancelled, and failures are passed over while [n] can still arrive. */
        public fun first(n: Int): Keep = First(n)

        /** Every answer there is once all branches ended or the timeout came, when there are [n] or more. */
        public fun atLeast(n: Int): Keep = AtLeast(n)
    }
}
