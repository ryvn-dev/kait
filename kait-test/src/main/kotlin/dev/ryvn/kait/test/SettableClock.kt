package dev.ryvn.kait.test

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** A clock that stands still until a test moves it. */
internal class SettableClock(private var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    @Synchronized
    override fun instant(): Instant = now

    @Synchronized
    fun set(instant: Instant) {
        now = instant
    }

    @Synchronized
    fun advance(duration: Duration) {
        now = now.plus(duration)
    }
}
