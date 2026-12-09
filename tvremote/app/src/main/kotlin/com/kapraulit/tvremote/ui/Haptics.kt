package com.kapraulit.tvremote.ui

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Drives the vibrator directly instead of View haptics, which phones silently skip when
 * "touch feedback" is off in system settings. Every press must be felt.
 */
class Haptics(context: Context) {
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION") context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    /** A crisp tick: the press was sent. */
    fun tick() = vibrate(
        if (Build.VERSION.SDK_INT >= 29) VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
        else VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE),
    )

    /** A distinct double buzz: the press did NOT go anywhere (device not connected). */
    fun fail() = vibrate(VibrationEffect.createWaveform(longArrayOf(0, 40, 60, 40), -1))

    private fun vibrate(effect: VibrationEffect) {
        runCatching { vibrator?.vibrate(effect) }
    }
}
