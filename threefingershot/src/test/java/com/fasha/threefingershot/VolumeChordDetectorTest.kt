package com.fasha.threefingershot

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeChordDetectorTest {

    private class FakeScheduler {
        data class Scheduled(val runAtMs: Long, val task: Runnable)
        val queue = mutableListOf<Scheduled>()
        var nowMs: Long = 1000L

        val schedule: (Long, Runnable) -> Unit = { delayMs, task ->
            queue.removeAll { it.task === task }
            queue.add(Scheduled(nowMs + delayMs, task))
        }

        val cancel: (Runnable) -> Unit = { task ->
            queue.removeAll { it.task === task }
        }

        fun advanceBy(deltaMs: Long) {
            val target = nowMs + deltaMs
            while (true) {
                val next = queue.filter { it.runAtMs <= target }.minByOrNull { it.runAtMs } ?: break
                queue.remove(next)
                nowMs = next.runAtMs
                next.task.run()
            }
            nowMs = target
        }
    }

    @Test
    fun `single volume tap and release adjusts volume once without showing bar early`() {
        val scheduler = FakeScheduler()
        var comboCount = 0
        val singleSteps = mutableListOf<Int>()
        val detector = VolumeChordDetector(
            comboWaitMs = 170L,
            holdRepeatIntervalMs = 85L,
            scheduleTask = scheduler.schedule,
            cancelTask = scheduler.cancel,
            onSingleVolumeStep = { singleSteps.add(it) },
            onComboTriggered = { comboCount++ }
        )

        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, 0, scheduler.nowMs))
        assertTrue(singleSteps.isEmpty())

        scheduler.advanceBy(60L)
        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_UP, 0, scheduler.nowMs))
        assertEquals(listOf(KeyEvent.KEYCODE_VOLUME_UP), singleSteps)
        assertEquals(0, comboCount)
        assertTrue(scheduler.queue.isEmpty())
        assertFalse(detector.hasActiveOrPendingState())
    }

    @Test
    fun `continuous single-button hold emits smooth repeats until release`() {
        val scheduler = FakeScheduler()
        var comboCount = 0
        val singleSteps = mutableListOf<Int>()
        val detector = VolumeChordDetector(
            comboWaitMs = 170L,
            holdRepeatIntervalMs = 85L,
            scheduleTask = scheduler.schedule,
            cancelTask = scheduler.cancel,
            onSingleVolumeStep = { singleSteps.add(it) },
            onComboTriggered = { comboCount++ }
        )

        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_DOWN, 0, scheduler.nowMs))
        scheduler.advanceBy(170L)
        assertEquals(1, singleSteps.size)
        scheduler.advanceBy(170L) // +2 repeat intervals (85ms * 2)
        assertEquals(3, singleSteps.size)
        assertTrue(singleSteps.all { it == KeyEvent.KEYCODE_VOLUME_DOWN })

        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_DOWN, 1, scheduler.nowMs))
        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_UP, 0, scheduler.nowMs))
        assertEquals(0, comboCount)
        assertTrue(scheduler.queue.isEmpty())
        assertFalse(detector.hasActiveOrPendingState())
    }

    @Test
    fun `rapid sequential up then down after release never triggers false combo`() {
        val scheduler = FakeScheduler()
        var comboCount = 0
        val singleSteps = mutableListOf<Int>()
        val detector = VolumeChordDetector(
            comboWaitMs = 170L,
            holdRepeatIntervalMs = 85L,
            scheduleTask = scheduler.schedule,
            cancelTask = scheduler.cancel,
            onSingleVolumeStep = { singleSteps.add(it) },
            onComboTriggered = { comboCount++ }
        )

        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, 0, scheduler.nowMs))
        scheduler.advanceBy(40L)
        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_UP, 0, scheduler.nowMs))
        scheduler.advanceBy(30L)
        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_DOWN, 0, scheduler.nowMs))
        scheduler.advanceBy(40L)
        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_UP, 0, scheduler.nowMs))

        assertEquals(0, comboCount)
        assertEquals(listOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN), singleSteps)
        assertFalse(detector.hasActiveOrPendingState())
    }

    @Test
    fun `simultaneous chord consumes both keys cleanly with zero volume steps`() {
        val scheduler = FakeScheduler()
        val triggeredFirstKeys = mutableListOf<Int>()
        val singleSteps = mutableListOf<Int>()
        val detector = VolumeChordDetector(
            comboWaitMs = 170L,
            holdRepeatIntervalMs = 85L,
            scheduleTask = scheduler.schedule,
            cancelTask = scheduler.cancel,
            onSingleVolumeStep = { singleSteps.add(it) },
            onComboTriggered = { firstKey -> triggeredFirstKeys.add(firstKey) }
        )

        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, 0, scheduler.nowMs))
        scheduler.advanceBy(35L)
        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_DOWN, 0, scheduler.nowMs))
        assertEquals(listOf(KeyEvent.KEYCODE_VOLUME_UP), triggeredFirstKeys)
        assertTrue(singleSteps.isEmpty())
        assertTrue(scheduler.queue.isEmpty())
        assertTrue(detector.hasActiveOrPendingState())

        scheduler.advanceBy(400L)
        assertTrue(singleSteps.isEmpty())
        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, 1, scheduler.nowMs))
        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_UP, 0, scheduler.nowMs))
        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_UP, 0, scheduler.nowMs))
        assertFalse(detector.hasActiveOrPendingState())
    }

    @Test
    fun `pressing second button after comboWaitMs window does not trigger chord`() {
        val scheduler = FakeScheduler()
        var comboCount = 0
        val singleSteps = mutableListOf<Int>()
        val detector = VolumeChordDetector(
            comboWaitMs = 170L,
            holdRepeatIntervalMs = 85L,
            scheduleTask = scheduler.schedule,
            cancelTask = scheduler.cancel,
            onSingleVolumeStep = { singleSteps.add(it) },
            onComboTriggered = { comboCount++ }
        )

        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, 0, scheduler.nowMs))
        scheduler.advanceBy(250L)
        assertEquals(listOf(KeyEvent.KEYCODE_VOLUME_UP), singleSteps)

        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_DOWN, 0, scheduler.nowMs))
        assertEquals(0, comboCount)
    }

    @Test
    fun `missing ACTION_UP terminates hold repeat at maxHoldRepeatSteps safety cap`() {
        val scheduler = FakeScheduler()
        val singleSteps = mutableListOf<Int>()
        val detector = VolumeChordDetector(
            comboWaitMs = 170L,
            holdRepeatIntervalMs = 85L,
            maxHoldRepeatSteps = 5,
            scheduleTask = scheduler.schedule,
            cancelTask = scheduler.cancel,
            onSingleVolumeStep = { singleSteps.add(it) },
            onComboTriggered = { }
        )

        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, 0, scheduler.nowMs))
        scheduler.advanceBy(10_000L)
        // Total hold steps capped cleanly at maxHoldRepeatSteps (5) and stops scheduling
        assertEquals(5, singleSteps.size)
        assertTrue(scheduler.queue.isEmpty())
    }

    @Test
    fun `cancelPendingWithoutClearingConsumed cancels pending step without resetting active combo consume`() {
        val scheduler = FakeScheduler()
        val singleSteps = mutableListOf<Int>()
        val detector = VolumeChordDetector(
            comboWaitMs = 170L,
            holdRepeatIntervalMs = 85L,
            scheduleTask = scheduler.schedule,
            cancelTask = scheduler.cancel,
            onSingleVolumeStep = { singleSteps.add(it) },
            onComboTriggered = { }
        )

        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, 0, scheduler.nowMs))
        detector.cancelPendingWithoutClearingConsumed()
        scheduler.advanceBy(500L)
        assertTrue(singleSteps.isEmpty())
        assertTrue(scheduler.queue.isEmpty())
    }

    @Test
    fun `stale consumedDown without ACTION_UP auto-clears after timeout`() {
        val scheduler = FakeScheduler()
        val detector = VolumeChordDetector(
            comboWaitMs = 170L,
            holdRepeatIntervalMs = 85L,
            scheduleTask = scheduler.schedule,
            cancelTask = scheduler.cancel,
            onSingleVolumeStep = { },
            onComboTriggered = { }
        )

        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, 0, scheduler.nowMs))
        detector.cancelPendingWithoutClearingConsumed()
        assertTrue(detector.hasActiveOrPendingState(scheduler.nowMs + 1_000L))
        // After >4s without ACTION_UP, stale consumed state auto-recovers
        assertFalse(detector.hasActiveOrPendingState(scheduler.nowMs + 4_500L))
    }

    @Test
    fun `default comboWaitMs is 155ms balancing snappy taps with reliable one-handed call chords`() {
        val scheduler = FakeScheduler()
        val singleSteps = mutableListOf<Int>()
        val detector = VolumeChordDetector(
            scheduleTask = scheduler.schedule,
            cancelTask = scheduler.cancel,
            onSingleVolumeStep = { singleSteps.add(it) },
            onComboTriggered = { }
        )

        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, 0, scheduler.nowMs))
        scheduler.advanceBy(154L)
        assertTrue("Should still wait for second key at 154ms", singleSteps.isEmpty())
        scheduler.advanceBy(1L)
        assertEquals("Should fire single volume step right at 155ms", listOf(KeyEvent.KEYCODE_VOLUME_UP), singleSteps)
    }
}
