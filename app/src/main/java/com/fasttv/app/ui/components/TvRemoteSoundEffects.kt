package com.fasttv.app.ui.components

import android.view.KeyEvent as AndroidKeyEvent
import android.view.SoundEffectConstants
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalView

object TvRemoteSoundEffectMapper {
    fun soundEffectForKeyDown(keyCode: Int, repeatCount: Int): Int? = when (keyCode) {
        AndroidKeyEvent.KEYCODE_DPAD_UP -> SoundEffectConstants.NAVIGATION_UP
        AndroidKeyEvent.KEYCODE_DPAD_DOWN -> SoundEffectConstants.NAVIGATION_DOWN
        AndroidKeyEvent.KEYCODE_DPAD_LEFT -> SoundEffectConstants.NAVIGATION_LEFT
        AndroidKeyEvent.KEYCODE_DPAD_RIGHT -> SoundEffectConstants.NAVIGATION_RIGHT
        AndroidKeyEvent.KEYCODE_DPAD_CENTER,
        AndroidKeyEvent.KEYCODE_ENTER,
        AndroidKeyEvent.KEYCODE_NUMPAD_ENTER -> {
            if (repeatCount == 0) SoundEffectConstants.CLICK else null
        }
        else -> null
    }
}

@Composable
fun Modifier.tvRemoteSoundEffects(): Modifier {
    val view = LocalView.current
    LaunchedEffect(view) {
        if (!view.isSoundEffectsEnabled) {
            view.isSoundEffectsEnabled = true
        }
    }
    var lastPlayedEventKey by remember(view) { mutableLongStateOf(Long.MIN_VALUE) }
    return this.onPreviewKeyEvent { keyEvent ->
        if (keyEvent.type == KeyEventType.KeyDown) {
            val native = keyEvent.nativeKeyEvent
            val effect = TvRemoteSoundEffectMapper.soundEffectForKeyDown(
                keyCode = native.keyCode,
                repeatCount = native.repeatCount
            )
            if (effect != null) {
                val eventKey = (native.eventTime shl 16) xor native.keyCode.toLong()
                if (native.eventTime == 0L || eventKey != lastPlayedEventKey) {
                    lastPlayedEventKey = eventKey
                    view.playSoundEffect(effect)
                }
            }
        }
        false
    }
}
