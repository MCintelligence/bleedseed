package com.sloplvi.vault

import org.junit.Assert.assertEquals
import org.junit.Test

class LockoutTest {
    private fun fail(s: Lockout.State, n: Int, e: Long, w: Long, b: Int = 7): Lockout.State { var x = s; repeat(n) { x = x.failed(e, w, b) }; return x }

    @Test fun fourWrongCodesDontLock() {
        val s = fail(Lockout.State(), 4, 1000, 5000)
        assertEquals(0, s.remaining(1000, 5000, 7))
    }

    @Test fun fifthLocksFor30sThenDoubles() {
        var s = fail(Lockout.State(), 5, 1_000, 50_000)
        assertEquals(30_000, s.remaining(1_000, 50_000, 7))
        assertEquals(10_000, s.remaining(21_000, 70_000, 7))
        assertEquals(0, s.remaining(31_000, 80_000, 7))
        s = fail(s, 5, 40_000, 90_000)
        assertEquals(60_000, s.remaining(40_000, 90_000, 7))
        repeat(6) { s = fail(s, 5, 0, 0) }
        assertEquals(8 * 60_000L, s.waitMs)                         // capped at 8 minutes
    }

    @Test fun changingTheClockDoesNothingSameBoot() {
        val s = fail(Lockout.State(), 5, 1_000, 50_000)
        assertEquals(30_000, s.remaining(1_000, 50_000 + 3_600_000, 7)) // wall clock moved an hour ahead
    }

    @Test fun afterRestartUsesWallClockAndNeverMoreThanTheWait() {
        val s = fail(Lockout.State(), 5, 9_000_000, 50_000)
        assertEquals(20_000, s.remaining(5, 60_000, 8))              // new boot: elapsed restarted
        assertEquals(30_000, s.remaining(5, 0, 8))                   // wall clock set back: still at most 30 s
        assertEquals(0, s.remaining(5, 90_000, 8))
    }
}
