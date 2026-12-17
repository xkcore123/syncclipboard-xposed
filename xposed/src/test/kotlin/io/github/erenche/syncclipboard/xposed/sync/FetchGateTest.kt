package io.github.erenche.syncclipboard.xposed.sync

import org.junit.Assert.*
import org.junit.Test

class FetchGateTest {
    @Test fun previousRequestCannotBlockOrReleaseNextSession() {
        val old = FetchGate()
        val next = FetchGate()
        assertTrue(old.begin(false))
        assertFalse(old.begin(true))
        assertTrue(next.begin(false))
        assertTrue(old.finish())
        assertFalse(next.begin(false))
        assertFalse(next.finish())
    }

    @Test fun pendingForceIsCoalescedAndConsumedOnlyOnce() {
        val gate = FetchGate()
        assertTrue(gate.begin(true))
        repeat(3) { assertFalse(gate.begin(true)) }
        assertTrue(gate.finish())
        assertTrue(gate.begin(true))
        assertFalse(gate.begin(false))
        assertFalse(gate.finish())
    }
}
