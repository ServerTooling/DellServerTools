package com.lilayam.dellservertools.voice

/**
 * Speak mode is open in this process. Our own alerts are then posted without a sound or vibration: a ping would duck
 * or cut the spoken reply. They are still shown (and the "Needs you" ones are what speak mode reads out anyway).
 */
object SpeakModeActive {
    @Volatile
    var on = false
}
