package com.lilayam.dellservertools.desktop.linux

import com.lilayam.dellservertools.desktop.storage.Keyring
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference

/**
 * The app's key in the user's keyring through libsecret (part of every Ubuntu desktop, so nothing to install), called
 * with JNA, which the app already has for DPAPI. One item, found by two attributes of libsecret's built-in
 * "network password" schema; its label is what the user sees in Passwords and Keys. The library is loaded on first use,
 * so a desktop without it fails the lookup (and gets the file key) instead of failing to start.
 */
class LibsecretKeyring(
    private val server: String = "dellservertools",
    private val item: String = "secrets-key",
) : Keyring {
    @Suppress("FunctionName")
    private interface Libsecret : Library {
        fun secret_get_schema(type: Int): Pointer
        fun secret_password_store_sync(
            schema: Pointer, collection: String?, label: String, password: String, cancellable: Pointer?,
            error: PointerByReference, vararg attributes: Any?,
        ): Int
        fun secret_password_lookup_sync(schema: Pointer, cancellable: Pointer?, error: PointerByReference, vararg attributes: Any?): Pointer?
        fun secret_password_clear_sync(schema: Pointer, cancellable: Pointer?, error: PointerByReference, vararg attributes: Any?): Int
        fun secret_password_free(password: Pointer)
    }

    @Suppress("FunctionName")
    private interface Glib : Library {
        fun g_error_free(error: Pointer)
    }

    private val lib: Libsecret by lazy { Native.load("secret-1", Libsecret::class.java) }
    private val glib: Glib by lazy { Native.load("glib-2.0", Glib::class.java) }

    // SECRET_SCHEMA_TYPE_COMPAT_NETWORK: its attributes include "server" and "object".
    private val schema: Pointer by lazy { lib.secret_get_schema(1) }

    /** Throws with GLib's message when the call set an error (the GError's message follows its domain and code). */
    private fun check(error: PointerByReference) {
        val e = error.value ?: return
        val message = e.getPointer(8)?.getString(0) ?: "unknown error"
        glib.g_error_free(e)
        throw IllegalStateException("Keyring: $message")
    }

    override fun lookup(): String? {
        val error = PointerByReference()
        val found = lib.secret_password_lookup_sync(schema, null, error, "server", server, "object", item, null)
        check(error)
        return found?.let { p -> p.getString(0).also { lib.secret_password_free(p) } }
    }

    override fun store(value: String) {
        val error = PointerByReference()
        val ok = lib.secret_password_store_sync(schema, null, "Dell Server Tools ($item)", value, null, error,
            "server", server, "object", item, null)
        check(error)
        if (ok == 0) throw IllegalStateException("Keyring: the key was not stored")
    }

    /** Removes the item (the keyring self-check only). */
    fun clear() {
        val error = PointerByReference()
        lib.secret_password_clear_sync(schema, null, error, "server", server, "object", item, null)
        check(error)
    }
}
