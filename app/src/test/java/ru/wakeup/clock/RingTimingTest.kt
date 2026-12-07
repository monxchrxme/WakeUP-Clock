package ru.wakeup.clock

import org.junit.Assert.assertEquals
import org.junit.Test

class RingTimingTest {
    private val ordinary = Alarm(1, persistence = Persistence.NORMAL, fadeInSeconds = 0)
    private fun session(alarm: Alarm = ordinary) = RingSession("timing", alarm, 1)

    @Test fun ordinaryPlaybackDoesNotPollEverySecond() {
        assertEquals(30_000L, RingTiming.nextDelay(session(), 120_000, false))
    }

    @Test fun volumeEnforcementAndFadeKeepTheirResponsiveness() {
        assertEquals(1_000L, RingTiming.nextDelay(session(ordinary.copy(persistence = Persistence.STRONG)), 120_000, false))
        val fading = session(ordinary.copy(fadeInSeconds = 30))
        assertEquals(1_000L, RingTiming.nextDelay(fading, 29_000, false))
        assertEquals(30_000L, RingTiming.nextDelay(fading, 30_000, false))
    }

    @Test fun lessFrequentHealthChecksDoNotDelayIrritation() {
        val irritating = session(ordinary.copy(irritationMinutes = 1))
        assertEquals(250L, RingTiming.nextDelay(irritating, 59_750, false))
        assertEquals(1_000L, RingTiming.nextDelay(irritating, 60_000, false))
        assertEquals(30_000L, RingTiming.nextDelay(irritating, 60_000, true))
    }

    @Test fun wakeCheckHasItsOwnLaterIrritationDeadline() {
        val check = session(ordinary.copy(irritationMinutes = 1)).copy(isWakeCheck = true)
        assertEquals(30_000L, RingTiming.nextDelay(check, 59_750, false))
        assertEquals(500L, RingTiming.nextDelay(check, 359_500, false))
        assertEquals(30_000L, RingTiming.nextDelay(check.copy(alarm = ordinary), 359_500, false))
    }

    @Test fun automaticPauseKeepsItsDeadlineAndCanRetryScheduling() {
        val repeating = session(ordinary.copy(autoRepeatMinutes = 5, ringLimitMinutes = 1))
        assertEquals(100L, RingTiming.nextDelay(repeating, 59_900, false))
        assertEquals(1_000L, RingTiming.nextDelay(repeating, 60_000, false))
        assertEquals(30_000L, RingTiming.nextDelay(repeating.copy(test = true), 59_900, false))
    }

    @Test fun earliestEnabledFeatureWins() {
        val both = session(ordinary.copy(irritationMinutes = 1, autoRepeatMinutes = 5, ringLimitMinutes = 2))
        assertEquals(100L, RingTiming.nextDelay(both, 59_900, false))
        assertEquals(100L, RingTiming.nextDelay(both, 119_900, true))
    }
}
