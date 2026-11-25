package com.fasha.threefingershot

import android.view.KeyEvent

/**
 * Buffering Volume Up + Volume Down chord detector that suppresses Android's native volume UI
 * during simultaneous chord presses while preserving responsive single-tap and hold volume steps.
 *
 * Invariant:
 * - Every intercepted key `ACTION_DOWN` returns `true` and tracks `consumedDownFor...`, ensuring
 *   its matching `ACTION_UP` also returns `true` so `PhoneWindowManager` never sees an unbalanced
 *   press or starts a runaway key-repeat timer.
 */
internal class VolumeChordDetector(
    private val comboWaitMs: Long = 170L,
    private val holdRepeatIntervalMs: Long = 85L,
    private val maxHoldRepeatSteps: Int = 140,
    private val scheduleTask: (delayMs: Long, task: Runnable) -> Unit = { _, _ -> },
    private val cancelTask: (task: Runnable) -> Unit = {},
    private val onSingleVolumeStep: (keyCode: Int) -> Unit = {},
    private val onComboTriggered: (firstKeyCode: Int) -> Unit
) {
    private var pendingKey = 0
    private var pendingKeyDownTime = 0L
    private var activeHoldKey = 0
    private var holdRepeatCount = 0
    private var consumedDownForVolUp = false
    private var consumedDownForVolDown = false
    private var lastConsumedEventMs = 0L

    private val holdPromoteRunnable = Runnable {
        val key = pendingKey
        if (key != 0) {
            pendingKey = 0
            pendingKeyDownTime = 0L
            activeHoldKey = key
            holdRepeatCount = 1
            onSingleVolumeStep(key)
            scheduleTask(holdRepeatIntervalMs, holdRepeatRunnable)
        }
    }

    private val holdRepeatRunnable: Runnable = object : Runnable {
        override fun run() {
            val key = activeHoldKey
            if (key != 0) {
                if (holdRepeatCount >= maxHoldRepeatSteps) {
                    activeHoldKey = 0
                    holdRepeatCount = 0
                    return
                }
                holdRepeatCount++
                onSingleVolumeStep(key)
                scheduleTask(holdRepeatIntervalMs, this)
            }
        }
    }

    fun hasActiveOrPendingState(nowMs: Long = -1L, staleTimeoutMs: Long = 4_000L): Boolean {
        if (pendingKey == 0 && activeHoldKey == 0 &&
            (consumedDownForVolUp || consumedDownForVolDown) &&
            nowMs > 0L && lastConsumedEventMs > 0L &&
            (nowMs - lastConsumedEventMs) > staleTimeoutMs
        ) {
            consumedDownForVolUp = false
            consumedDownForVolDown = false
            lastConsumedEventMs = 0L
            return false
        }
        return pendingKey != 0 ||
            activeHoldKey != 0 ||
            consumedDownForVolUp ||
            consumedDownForVolDown
    }

    /** Cancels pending/repeating volume steps while preserving balanced ACTION_UP consumption state. */
    fun cancelPendingWithoutClearingConsumed() {
        cancelTask(holdPromoteRunnable)
        cancelTask(holdRepeatRunnable)
        pendingKey = 0
        pendingKeyDownTime = 0L
        activeHoldKey = 0
        holdRepeatCount = 0
    }

    fun reset() {
        cancelPendingWithoutClearingConsumed()
        consumedDownForVolUp = false
        consumedDownForVolDown = false
        lastConsumedEventMs = 0L
    }

    fun onVolumeKeyEvent(keyCode: Int, action: Int, repeatCount: Int, nowMs: Long): Boolean {
        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return false
        }
        val isUp = keyCode == KeyEvent.KEYCODE_VOLUME_UP

        if (action == KeyEvent.ACTION_DOWN) {
            lastConsumedEventMs = nowMs
            if (isUp) {
                consumedDownForVolUp = true
            } else {
                consumedDownForVolDown = true
            }

            if (repeatCount > 0) {
                // Repeat ticks are driven smoothly by holdRepeatRunnable once activeHoldKey is promoted.
                return true
            }

            val otherKey = if (isUp) KeyEvent.KEYCODE_VOLUME_DOWN else KeyEvent.KEYCODE_VOLUME_UP
            val curPending = pendingKey
            if (curPending == otherKey && pendingKeyDownTime > 0L && (nowMs - pendingKeyDownTime) in 0..comboWaitMs) {
                cancelTask(holdPromoteRunnable)
                pendingKey = 0
                pendingKeyDownTime = 0L
                activeHoldKey = 0
                holdRepeatCount = 0
                cancelTask(holdRepeatRunnable)
                onComboTriggered(otherKey)
                return true
            }

            // If the other key had already timed out into continuous hold, stop repeating it
            // cleanly while keeping consumedDown tracking for balanced ACTION_UP handling.
            if (activeHoldKey != 0) {
                cancelTask(holdRepeatRunnable)
                activeHoldKey = 0
                holdRepeatCount = 0
            }

            cancelTask(holdPromoteRunnable)
            pendingKey = keyCode
            pendingKeyDownTime = nowMs
            scheduleTask(comboWaitMs, holdPromoteRunnable)
            return true
        }

        if (action == KeyEvent.ACTION_UP) {
            val wasConsumed = if (isUp) {
                consumedDownForVolUp.also { consumedDownForVolUp = false }
            } else {
                consumedDownForVolDown.also { consumedDownForVolDown = false }
            }

            if (pendingKey == keyCode) {
                cancelTask(holdPromoteRunnable)
                pendingKey = 0
                pendingKeyDownTime = 0L
                onSingleVolumeStep(keyCode)
                return true
            }

            if (activeHoldKey == keyCode) {
                cancelTask(holdRepeatRunnable)
                activeHoldKey = 0
                holdRepeatCount = 0
                return true
            }

            return wasConsumed
        }

        return false
    }
}
