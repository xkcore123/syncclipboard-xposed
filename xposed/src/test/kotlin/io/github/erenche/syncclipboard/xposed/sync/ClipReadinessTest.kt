package io.github.erenche.syncclipboard.xposed.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipReadinessTest {
    @Test fun mediaNeedsConfirmedPublicationAndImagesCannotBeEmpty() {
        assertFalse(clipReady(true, null, 123, true))
        assertFalse(clipReady(true, true, 123, true))
        assertFalse(clipReady(true, false, 0, true))
        assertTrue(clipReady(true, false, 123, true))
        assertFalse(clipReady(false, null, 0, true))
        assertTrue(clipReady(false, null, null, true))
        assertTrue(clipReady(false, null, 0, false))
        assertTrue(clipReady(true, false, 0, false))
    }

    @Test fun timingSeparatesDispatchWaitArchiveAndRootQueue() {
        var now = 100L
        val t = ClipTiming { now }
        now += 15
        t.startWait()
        now += 3500
        t.endWait()
        now += 37
        t.endPreparation()
        now += 53
        val line = t.report("root-queued")
        assertEquals("ClipUpload result=root-queued dispatchMs=15 waitMs=3500 prepareMs=37 uploadMs=53 totalMs=3605", line)
        assertEquals(line, io.github.erenche.syncclipboard.common.util.SafeDiagnostics.redact(line))
    }

    @Test fun clearedDuringPublicationDropsEvenTheLastItem() = runBlocking {
        var generation = 1
        val result = awaitClipUris(listOf("shot"), { generation != 1 }, { 0L }) { _, _ ->
            generation++
            true
        }
        assertFalse(result)
    }

    @Test fun replacedBeforeReadingSkipsProvider() = runBlocking {
        assertFalse(awaitClipUris(listOf("old"), { true }, { 0L }) { _, _ -> error("stale read") })
    }

    @Test fun delayedScreenshotLeavesOnlyRemainingBudgetForNextFile() = runBlocking {
        var now = 42L
        val budgets = mutableListOf<Long>()
        val ready = awaitClipUris(listOf("shot", "photo"), { false }, { now }) { _, ms ->
            budgets.add(ms)
            now += 3_500L
            true
        }
        assertTrue(ready)
        assertEquals(listOf(CLIP_URI_READY_TIMEOUT_MS, CLIP_URI_READY_TIMEOUT_MS - 3_500L), budgets)
    }

    @Test fun exhaustedBudgetDoesNotStartAnotherWait() = runBlocking {
        var now = 0L
        val ready = awaitClipUris(listOf(1, 2), { false }, { now }) { item, ms ->
            assertEquals(1, item)
            now += ms
            true
        }
        assertFalse(ready)
    }

    @Test fun unpublishedItemRejectsWholeGroup() = runBlocking {
        val ready = awaitClipUris(listOf(1, 2, 3), { false }, { 0L }) { item, _ ->
            check(item < 3)
            item != 2
        }
        assertFalse(ready)
    }
}
