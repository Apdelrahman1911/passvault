package com.passvault.desktop.quickaccess

import com.passvault.desktop.OperatingSystem
import com.passvault.desktop.getOperatingSystem
import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import javax.swing.SwingUtilities

/** Ctrl+Alt+P. Tray and in-window search remain available when registration is denied by the desktop. */
internal object GlobalQuickAccessShortcut {
    suspend fun listen(open: () -> Unit) = withContext(Dispatchers.IO) {
        val dispatch = { SwingUtilities.invokeLater(open) }
        when (getOperatingSystem()) {
            OperatingSystem.LINUX -> if (System.getenv("DISPLAY") != null) linux(dispatch)
            OperatingSystem.MACOS -> mac(dispatch)
            OperatingSystem.WINDOWS -> windows(dispatch)
            else -> Unit
        }
    }

    // Windows associates a hotkey with the registering thread's message queue.
    private suspend fun windows(open: () -> Unit) = kotlinx.coroutines.runInterruptible {
        val api = Native.load("user32", User32::class.java)
        val id = 0x5056
        if (api.RegisterHotKey(null, id, 0x4003, 0x50) != 0) {
            try {
                Memory(64).use { message ->
                    while (!Thread.currentThread().isInterrupted) {
                        if (api.PeekMessageW(message, null, 0x0312, 0x0312, 1) != 0) open()
                        else Thread.sleep(100)
                    }
                }
            } finally {
                api.UnregisterHotKey(null, id)
            }
        }
    }

    @Suppress("FunctionNaming")
    private interface User32 : com.sun.jna.win32.StdCallLibrary {
        fun RegisterHotKey(window: Pointer?, id: Int, modifiers: Int, key: Int): Int
        fun PeekMessageW(message: Pointer, window: Pointer?, first: Int, last: Int, remove: Int): Int
        fun UnregisterHotKey(window: Pointer?, id: Int): Int
    }

    private suspend fun linux(open: () -> Unit) {
        val xcb = Native.load("xcb", Xcb::class.java)
        val libc = Native.load("c", Libc::class.java)
        val screen = IntByReference()
        val connection = xcb.xcb_connect(null, screen)
        try {
            if (xcb.xcb_connection_has_error(connection) != 0) return
            val iter = xcb.xcb_setup_roots_iterator(xcb.xcb_get_setup(connection))
            repeat(screen.value) { xcb.xcb_screen_next(iter.pointer); iter.read() }
            val root = requireNotNull(iter.data).getInt(0)
            val key = findKey(xcb, libc, connection)
            for (locks in listOf(0, 2, 16, 18)) {
                val cookie = xcb.xcb_grab_key_checked(connection, 0, root, (12 or locks).toShort(), key, 1, 1)
                val error = xcb.xcb_request_check(connection, cookie)
                if (error != null) {
                    libc.free(error)
                    if (locks == 0) return
                }
            }
            poll(connection, xcb, libc, open)
        } finally {
            xcb.xcb_disconnect(connection)
        }
    }

    private fun findKey(api: Xcb, libc: Libc, connection: Pointer): Byte {
        // Core X11 setup packet contains the server's inclusive keycode range at offsets 34 and 35.
        val setup = api.xcb_get_setup(connection)
        val first = setup.getByte(34).toInt() and 255
        val last = setup.getByte(35).toInt() and 255
        require(first in 1..last)
        val request = api.xcb_get_keyboard_mapping(connection, first.toByte(), (last - first + 1).toByte())
        val reply = requireNotNull(api.xcb_get_keyboard_mapping_reply(connection, request, null))
        return try {
            val stride = reply.getByte(1).toInt() and 255
            require(stride > 0)
            val symbols = api.xcb_get_keyboard_mapping_keysyms(reply)
            (first..last).first { symbols.getInt((it - first) * stride * 4L) == 'p'.code }.toByte()
        } finally {
            libc.free(reply)
        }
    }

    private suspend fun poll(connection: Pointer, xcb: Xcb, libc: Libc, open: () -> Unit) {
        while (xcb.xcb_connection_has_error(connection) == 0) {
            val event = xcb.xcb_poll_for_event(connection)
            if (event == null) delay(100) else {
                try {
                    if (event.getByte(0).toInt() == 2) open()
                } finally {
                    libc.free(event)
                }
            }
        }
    }

    private suspend fun mac(open: () -> Unit) {
        val api = Native.load("Carbon", Carbon::class.java)
        val target = api.GetApplicationEventTarget()
        val types = Memory(8).apply { setInt(0, 0x6b657962); setInt(4, 5) }
        val callback = Handler { _, event, _ ->
            val id = Memory(8)
            val status = api.GetEventParameter(event, 0x2d2d2d2d, 0x686b6964, null, 8, null, id)
            if (status == 0 && id.getInt(0) == SIGNATURE && id.getInt(4) == 1) {
                open()
                0
            } else -9874
        }
        val handler = PointerByReference()
        if (api.InstallEventHandler(target, callback, 1, types, null, handler) != 0) return
        try {
            val ref = PointerByReference()
            if (api.RegisterEventHotKey(35, 0x1800, HotkeyId(), target, 0, ref) == 0) {
                try { awaitCancellation() } finally { api.UnregisterEventHotKey(ref.value) }
            }
        } finally {
            api.RemoveEventHandler(handler.value)
            java.lang.ref.Reference.reachabilityFence(callback)
        }
    }

    private const val SIGNATURE = 0x50565141

    @Structure.FieldOrder("signature", "id")
    class HotkeyId : Structure(), Structure.ByValue {
        @JvmField var signature = SIGNATURE
        @JvmField var id = 1
    }

    @Structure.FieldOrder("data", "remaining", "index")
    class Iterator : Structure(), Structure.ByValue {
        @JvmField var data: Pointer? = null
        @JvmField var remaining = 0
        @JvmField var index = 0
    }

    private fun interface Handler : Callback { fun invoke(next: Pointer?, event: Pointer, data: Pointer?): Int }

    @Suppress("FunctionNaming", "LongParameterList")
    private interface Carbon : Library {
        fun GetApplicationEventTarget(): Pointer
        fun InstallEventHandler(
            target: Pointer, callback: Handler, count: Int, types: Pointer, data: Pointer?, out: PointerByReference,
        ): Int
        fun RegisterEventHotKey(
            code: Int, mods: Int, id: HotkeyId, target: Pointer, flags: Int, out: PointerByReference,
        ): Int
        fun GetEventParameter(
            event: Pointer, name: Int, type: Int, actual: Pointer?, size: Int, used: Pointer?, out: Pointer,
        ): Int
        fun UnregisterEventHotKey(key: Pointer): Int
        fun RemoveEventHandler(ref: Pointer): Int
    }

    // Mirrors the native XCB connection and keyboard event ABI.
    @Suppress("FunctionNaming", "LongParameterList", "TooManyFunctions")
    private interface Xcb : Library {
        fun xcb_connect(name: String?, screen: IntByReference): Pointer
        fun xcb_get_keyboard_mapping(connection: Pointer, first: Byte, count: Byte): Int
        fun xcb_get_keyboard_mapping_reply(connection: Pointer, cookie: Int, error: Pointer?): Pointer?
        fun xcb_get_keyboard_mapping_keysyms(reply: Pointer): Pointer
        fun xcb_disconnect(connection: Pointer)
        fun xcb_connection_has_error(connection: Pointer): Int
        fun xcb_get_setup(connection: Pointer): Pointer
        fun xcb_setup_roots_iterator(setup: Pointer): Iterator
        fun xcb_screen_next(iterator: Pointer)
        fun xcb_grab_key_checked(
            connection: Pointer, events: Byte, root: Int, mods: Short, key: Byte, pointerMode: Byte, keyboardMode: Byte,
        ): Int
        fun xcb_request_check(connection: Pointer, cookie: Int): Pointer?
        fun xcb_poll_for_event(connection: Pointer): Pointer?
    }

    private interface Libc : Library { fun free(value: Pointer) }
}
