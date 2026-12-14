package com.sloplvi.vault

import android.content.Context
import android.os.SystemClock
import android.provider.Settings

/**
 * Wrong-code lockout, shared by the keypad and the dialer code and kept on disk, so closing the app,
 * turning the screen or sending fake dialer-code messages from another app can't get around it.
 *
 * 5 wrong codes in a row lock entry for 30 s; each further lockout doubles, up to 8 minutes. A right code
 * clears it all. Time is measured with the clock that counts since boot (changing the phone's clock does
 * nothing); after a restart that clock starts over, so the wall clock is used instead, and either way the
 * wait never exceeds the lockout's own length.
 */
object Lockout {
    const val TRIES = 5
    private const val BASE_MS = 30_000L
    private const val MAX_STRIKES = 5                    // 30 s, 1, 2, 4, 8 min

    /** The pure rule, separate from storage so it can be unit-tested. */
    data class State(
        val fails: Int = 0, val strikes: Int = 0,
        val untilElapsed: Long = 0, val untilWall: Long = 0, val waitMs: Long = 0, val boot: Int = -1,
    ) {
        fun remaining(elapsedNow: Long, wallNow: Long, bootNow: Int): Long {
            if (waitMs <= 0) return 0
            val r = if (boot == bootNow && boot != -1) untilElapsed - elapsedNow else untilWall - wallNow
            return r.coerceIn(0, waitMs)
        }

        fun failed(elapsedNow: Long, wallNow: Long, bootNow: Int): State {
            val f = fails + 1
            if (f < TRIES) return copy(fails = f)
            val s = (strikes + 1).coerceAtMost(MAX_STRIKES)
            val w = BASE_MS shl (s - 1)
            return State(0, s, elapsedNow + w, wallNow + w, w, bootNow)
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("lockout", Context.MODE_PRIVATE)
    private fun bootCount(ctx: Context) = runCatching { Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT) }.getOrDefault(-1)

    private fun load(ctx: Context) = prefs(ctx).let {
        State(it.getInt("fails", 0), it.getInt("strikes", 0), it.getLong("until_e", 0), it.getLong("until_w", 0), it.getLong("wait", 0), it.getInt("boot", -1))
    }

    private fun save(ctx: Context, s: State) {
        prefs(ctx).edit().putInt("fails", s.fails).putInt("strikes", s.strikes).putLong("until_e", s.untilElapsed)
            .putLong("until_w", s.untilWall).putLong("wait", s.waitMs).putInt("boot", s.boot).commit()
    }

    /** Milliseconds left before another code may be tried (0 = go ahead). */
    @Synchronized
    fun remainingMs(ctx: Context): Long =
        load(ctx).remaining(SystemClock.elapsedRealtime(), System.currentTimeMillis(), bootCount(ctx))

    /** Records a wrong code; returns how long entry is now locked for (0 if not locked yet). */
    @Synchronized
    fun failed(ctx: Context): Long {
        val s = load(ctx).failed(SystemClock.elapsedRealtime(), System.currentTimeMillis(), bootCount(ctx))
        save(ctx, s)
        return if (s.fails == 0) s.waitMs else 0
    }

    @Synchronized
    fun succeeded(ctx: Context) { prefs(ctx).edit().clear().commit() }

    fun waitText(ms: Long): String {
        val s = (ms + 999) / 1000
        return if (s < 60) "Too many tries. Wait $s seconds" else "Too many tries. Wait ${(s + 59) / 60} minutes"
    }
}
