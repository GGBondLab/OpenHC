package io.github.gcbond.openhc.fusion

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 528 请求时序：101 + 能力/网络应答入队后 250ms 首发、6 秒兜底、15 秒重试最多 3 次、停止取消。 */
class FusionListRequestsTest {

    private class ManualScheduler {
        val pending = ArrayList<Pair<Runnable, Long>>()
        val cancelled = ArrayList<Runnable>()

        fun schedule(runnable: Runnable, delayMillis: Long) {
            pending += runnable to delayMillis
        }

        fun cancel(runnable: Runnable) {
            cancelled += runnable
            pending.removeAll { it.first === runnable }
        }

        fun nextDelay(): Long? = pending.firstOrNull()?.second

        fun runNext(): Long {
            val (runnable, delay) = pending.removeAt(0)
            runnable.run()
            return delay
        }
    }

    private fun fixture(): Triple<ManualScheduler, MutableList<String>, FusionListRequests> {
        val scheduler = ManualScheduler()
        val triggers = ArrayList<String>()
        val requests = FusionListRequests(
            schedule = scheduler::schedule,
            cancel = scheduler::cancel,
            request = { triggers += it },
        )
        return Triple(scheduler, triggers, requests)
    }

    @Test
    fun starts250msAfter101AndBothRepliesAreQueued() {
        val (scheduler, triggers, requests) = fixture()
        requests.onDeviceInfo()
        assertEquals(6_000L, scheduler.nextDelay(), "101 后先排 6 秒兜底")
        requests.onReplyQueued("1")
        assertEquals(6_000L, scheduler.nextDelay(), "还缺网络应答")
        requests.onReplyQueued("2")
        assertEquals(250L, scheduler.nextDelay(), "两类应答都入队后改排 250ms 首发")
        assertTrue(scheduler.cancelled.size == 1)
        assertEquals(250L, scheduler.runNext())
        assertEquals(1, triggers.size)
        assertTrue(requests.started)
        assertEquals(15_000L, scheduler.nextDelay(), "首发后安排 15 秒重试")
    }

    @Test
    fun fallsBackAfterSixSecondsThenRetriesThreeTimes() {
        val (scheduler, triggers, requests) = fixture()
        requests.onDeviceInfo()
        requests.onReplyQueued("1")
        assertEquals(6_000L, scheduler.runNext())
        assertEquals(1, triggers.size)
        assertTrue("6秒后首发" in triggers.single())
        repeat(3) {
            assertEquals(15_000L, scheduler.runNext())
        }
        assertEquals(4, triggers.size)
        assertTrue(triggers[1].contains("重试 1/3"))
        assertTrue(triggers[3].contains("重试 3/3"))
        assertTrue(scheduler.pending.isEmpty(), "重试 3 次后不再排任务")
    }

    @Test
    fun stopCancelsPendingFirstAttemptAndRetry() {
        val (scheduler, triggers, requests) = fixture()
        requests.onDeviceInfo()
        requests.stop()
        assertTrue(scheduler.pending.isEmpty())
        assertFalse(requests.started)
        assertTrue(triggers.isEmpty())

        val (scheduler2, triggers2, requests2) = fixture()
        requests2.onDeviceInfo()
        requests2.onReplyQueued("1")
        requests2.onReplyQueued("2")
        scheduler2.runNext()
        assertEquals(1, triggers2.size)
        requests2.stop()
        assertTrue(scheduler2.pending.isEmpty())
        assertEquals(1, triggers2.size)
    }

    @Test
    fun duplicateDeviceInfoAndRepliesDoNotRestartTiming() {
        val (scheduler, _, requests) = fixture()
        requests.onDeviceInfo()
        requests.onDeviceInfo()
        assertEquals(1, scheduler.pending.size)
        requests.onReplyQueued("1")
        requests.onReplyQueued("1")
        requests.onReplyQueued("2")
        assertEquals(1, scheduler.pending.size)
        scheduler.runNext()
        requests.onReplyQueued("2")
        assertEquals(1, scheduler.pending.size, "首发后重复应答不再重排")
    }
}
