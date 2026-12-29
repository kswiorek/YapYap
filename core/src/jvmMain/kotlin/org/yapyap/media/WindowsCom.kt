package org.yapyap.media

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary

// What talking to Windows' COM objects through JNA takes, and building our own.

/** Runs [block] with COM initialised for this thread in the multithreaded apartment. */
internal fun <T> inComApartment(block: () -> T): T {
    val hr = ole32.getFunction("CoInitializeEx", Function.ALT_CONVENTION).invokeInt(arrayOf(null, COINIT_MULTITHREADED))
    // S_FALSE: already initialised here, still to be balanced; RPC_E_CHANGED_MODE: another apartment, left alone.
    val owned = hr == S_OK || hr == S_FALSE
    if (!owned && hr != RPC_E_CHANGED_MODE) hr.check("CoInitializeEx")
    try {
        return block()
    } finally {
        if (owned) ole32.getFunction("CoUninitialize", Function.ALT_CONVENTION).invokeVoid(arrayOf())
    }
}

/** Calls this COM object's method at vtable [index], with the object itself as the first argument. */
internal fun Pointer.call(index: Int, vararg args: Any?): Int {
    val method = getPointer(0).getPointer(index.toLong() * Native.POINTER_SIZE)
    return Function.getFunction(method, Function.ALT_CONVENTION).invokeInt(arrayOf(this, *args))
}

internal fun Pointer.release() {
    call(IUNKNOWN_RELEASE)
}

internal fun Int.check(what: String): Int {
    if (this < 0) error("$what failed: HRESULT 0x${toUInt().toString(16)}")
    return this
}

internal fun guid(text: String): Memory = Memory(GUID_SIZE.toLong()).apply { write(0, guidBytes(text), 0, GUID_SIZE) }

/** A GUID's in-memory bytes: the first three groups little-endian, the last two as written. */
private fun guidBytes(text: String): ByteArray {
    val hex = text.replace("-", "")
    fun group(from: Int, bytes: Int) =
        (0 until bytes).map { hex.substring(from + 2 * it, from + 2 * it + 2).toInt(16).toByte() }
    return (group(0, 4).reversed() + group(8, 2).reversed() + group(12, 2).reversed() + group(16, 8)).toByteArray()
}

internal val ole32: NativeLibrary by lazy { NativeLibrary.getInstance("Ole32") }

/** `QueryInterface` of a COM object of ours that is its own only interface: it answers to [iids]. */
internal fun interfaces(vararg iids: String): QueryInterface {
    val known = iids.map(::guidBytes)
    return QueryInterface { self, riid, ppv ->
        val wanted = riid.getByteArray(0, GUID_SIZE)
        if (known.any { it.contentEquals(wanted) }) {
            ppv.setPointer(0, self)
            S_OK
        } else {
            ppv.setPointer(0, null)
            E_NOINTERFACE
        }
    }
}

internal fun interface QueryInterface : StdCallLibrary.StdCallCallback {
    fun invoke(self: Pointer, riid: Pointer, ppv: Pointer): Int
}

internal fun interface RefCount : StdCallLibrary.StdCallCallback {
    fun invoke(self: Pointer): Int
}

internal const val IID_IUNKNOWN = "00000000-0000-0000-C000-000000000046"
internal const val IUNKNOWN_QUERY_INTERFACE = 0
private const val IUNKNOWN_RELEASE = 2
internal const val S_OK = 0
private const val S_FALSE = 1
private const val E_NOINTERFACE = 0x80004002.toInt()
private const val RPC_E_CHANGED_MODE = 0x80010106.toInt()
private const val COINIT_MULTITHREADED = 0
private const val GUID_SIZE = 16
