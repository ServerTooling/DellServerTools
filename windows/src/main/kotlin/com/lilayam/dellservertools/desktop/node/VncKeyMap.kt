package com.lilayam.dellservertools.desktop.node

import androidx.compose.ui.input.key.Key
import com.lilayam.dellservertools.core.vnc.Keysyms

/** Compose key events to the X11 keysyms a VNC key event carries. */
object VncKeyMap {
    private val special: Map<Key, Int> = mapOf(
        Key.Enter to Keysyms.ENTER,
        Key.NumPadEnter to Keysyms.ENTER,
        Key.Backspace to Keysyms.BACKSPACE,
        Key.Tab to Keysyms.TAB,
        Key.Escape to Keysyms.ESCAPE,
        Key.DirectionLeft to Keysyms.LEFT,
        Key.DirectionUp to Keysyms.UP,
        Key.DirectionRight to Keysyms.RIGHT,
        Key.DirectionDown to Keysyms.DOWN,
        Key.Home to Keysyms.HOME,
        Key.MoveEnd to Keysyms.END,
        Key.PageUp to Keysyms.PAGE_UP,
        Key.PageDown to Keysyms.PAGE_DOWN,
        Key.Insert to Keysyms.INSERT,
        Key.Delete to Keysyms.DELETE,
        Key.ShiftLeft to Keysyms.SHIFT,
        Key.ShiftRight to Keysyms.SHIFT,
        Key.CtrlLeft to Keysyms.CTRL,
        Key.CtrlRight to Keysyms.CTRL,
        Key.AltLeft to Keysyms.ALT,
        Key.AltRight to Keysyms.ALT,
        Key.MetaLeft to Keysyms.SUPER,
        Key.MetaRight to Keysyms.SUPER,
    ) + (1..12).associate { n -> functionKey(n) to Keysyms.f(n) }

    private fun functionKey(n: Int): Key = listOf(
        Key.F1, Key.F2, Key.F3, Key.F4, Key.F5, Key.F6, Key.F7, Key.F8, Key.F9, Key.F10, Key.F11, Key.F12,
    )[n - 1]

    private val letters = listOf(
        Key.A, Key.B, Key.C, Key.D, Key.E, Key.F, Key.G, Key.H, Key.I, Key.J, Key.K, Key.L, Key.M,
        Key.N, Key.O, Key.P, Key.Q, Key.R, Key.S, Key.T, Key.U, Key.V, Key.W, Key.X, Key.Y, Key.Z,
    )

    /**
     * The keysym for pressing [key] when it types [codePoint] (0 or a control character when it types nothing, as
     * with Ctrl held), or null for a key the VM has no use for.
     */
    fun keysym(key: Key, codePoint: Int): Int? {
        special[key]?.let { return it }
        if (codePoint in 0x20..0x10ffff && codePoint != 0x7f && codePoint != 0xffff) {
            return if (codePoint > 0xffff) 0x01000000 or codePoint else Keysyms.forChar(codePoint.toChar())
        }
        letters.indexOf(key).takeIf { it >= 0 }?.let { return 'a'.code + it }
        return when (key) {
            Key.Spacebar -> ' '.code
            else -> null
        }
    }
}
