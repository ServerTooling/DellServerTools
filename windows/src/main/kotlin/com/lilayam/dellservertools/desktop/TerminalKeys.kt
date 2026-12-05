package com.lilayam.dellservertools.desktop

import androidx.compose.ui.input.key.Key

/** Bytes a terminal expects for a key press, or null when the key is not for the terminal (plain modifiers etc.). */
object TerminalKeys {
    fun sequence(key: Key, ctrl: Boolean, typed: Char?): String? {
        when (key) {
            Key.Enter, Key.NumPadEnter -> return "\r"
            Key.Backspace -> return "\u007f"
            Key.Tab -> return "\t"
            Key.Escape -> return "\u001b"
            Key.DirectionUp -> return "\u001b[A"
            Key.DirectionDown -> return "\u001b[B"
            Key.DirectionRight -> return "\u001b[C"
            Key.DirectionLeft -> return "\u001b[D"
            Key.Home -> return "\u001b[H"
            Key.MoveEnd -> return "\u001b[F"
            Key.Delete -> return "\u001b[3~"
            Key.PageUp -> return "\u001b[5~"
            Key.PageDown -> return "\u001b[6~"
            Key.Insert -> return "\u001b[2~"
        }
        val c = typed ?: return null
        if (ctrl && c.lowercaseChar() in 'a'..'z') return (c.lowercaseChar() - 'a' + 1).toChar().toString()
        if (ctrl) return null
        return if (c.isISOControl()) null else c.toString()
    }
}
