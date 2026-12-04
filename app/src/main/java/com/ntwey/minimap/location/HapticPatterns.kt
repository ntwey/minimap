package com.ntwey.minimap.location

import android.content.Context
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager

/**
 * Distinct tactile haptic signatures for Pixel Watch 3 navigation & Witcher Senses (F2, F3)
 * using Android 14+ [VibrationAttributes] (also resolves P3).
 */
object HapticPatterns {

    private val navigationAttrs: VibrationAttributes by lazy {
        VibrationAttributes.Builder()
            .setUsage(VibrationAttributes.USAGE_NOTIFICATION)
            .build()
    }

    private val touchAttrs: VibrationAttributes by lazy {
        VibrationAttributes.Builder()
            .setUsage(VibrationAttributes.USAGE_TOUCH)
            .build()
    }

    fun playShortTick(context: Context) {
        vibrate(
            context = context,
            effect = VibrationEffect.createOneShot(28L, VibrationEffect.DEFAULT_AMPLITUDE),
            attrs = touchAttrs,
        )
    }

    fun playDiscovery(context: Context) {
        vibrate(
            context = context,
            effect = VibrationEffect.createWaveform(longArrayOf(0, 60, 80, 120), -1),
            attrs = navigationAttrs,
        )
    }

    /**
     * Distinct turn-by-turn tactile patterns so wrist-down walking navigation is unmistakable:
     * - LEFT: two crisp short taps
     * - RIGHT: one firm longer pulse
     * - UTURN: three rapid taps
     * - ARRIVED: double swell
     */
    fun playTurnCue(context: Context, direction: TurnDirection) {
        val effect = when (direction) {
            TurnDirection.LEFT -> VibrationEffect.createWaveform(longArrayOf(0, 45, 70, 45), -1)
            TurnDirection.RIGHT -> VibrationEffect.createOneShot(115L, VibrationEffect.DEFAULT_AMPLITUDE)
            TurnDirection.UTURN -> VibrationEffect.createWaveform(longArrayOf(0, 40, 55, 40, 55, 40), -1)
            TurnDirection.ARRIVED -> VibrationEffect.createWaveform(longArrayOf(0, 55, 75, 130), -1)
        }
        vibrate(context, effect, navigationAttrs)
    }

    /** Soft proximity heartbeat scaled by Witcher Senses warmth (`intensity` in `0..1`). */
    fun playSonarPulse(context: Context, intensity: Float) {
        val amp = (65 + (intensity.coerceIn(0f, 1f) * 145f)).toInt().coerceIn(50, 220)
        val durationMs = (22L + (intensity.coerceIn(0f, 1f) * 20f).toLong())
        vibrate(
            context = context,
            effect = VibrationEffect.createOneShot(durationMs, amp),
            attrs = navigationAttrs,
        )
    }

    private fun vibrate(context: Context, effect: VibrationEffect, attrs: VibrationAttributes) {
        val vm = context.getSystemService(VibratorManager::class.java) ?: return
        vm.defaultVibrator.vibrate(effect, attrs)
    }
}
