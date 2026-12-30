package org.yapyap.media

import com.sun.jna.CallbackReference
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import java.lang.ref.Reference

/**
 * Runs [create], which creates libwebrtc's audio module on this thread, with Windows' own echo canceller unavailable
 * to this process. The module looks for that canceller once, as it is created, and records through it when it is
 * there; webrtc-java has no switch for it. Windows' canceller ends the recording for good when playout stops, and
 * leaves more echo than libwebrtc's own, which runs in its place. If Windows takes no replacement, the module is
 * created as it is.
 */
internal fun <T> withoutWindowsEchoCanceller(create: () -> T): T = inComApartment {
    val refusal = RefusingClassFactory()
    val registration = IntByReference()
    val result = ole32.getFunction("CoRegisterClassObject", Function.ALT_CONVENTION).invokeInt(
        arrayOf(guid(CLSID_CWMAUDIOAEC), refusal.self, CLSCTX_INPROC_SERVER, REGCLS_MULTIPLEUSE, registration)
    )
    if (result < 0) {
        AppLog.warn(
            component = LogComponent.MEDIA,
            event = LogEvent.MEDIA_SOURCE_FAILED,
            message = "Calls record through Windows' own echo canceller: it could not be replaced",
            fields = mapOf("hresult" to result.toUInt().toString(16)),
        )
        return@inComApartment create()
    }
    try {
        create()
    } finally {
        ole32.getFunction("CoRevokeClassObject", Function.ALT_CONVENTION).invokeInt(arrayOf(registration.value))
        // Windows may call it until then.
        Reference.reachabilityFence(refusal)
    }
}

/** An `IClassFactory` that creates nothing. */
private class RefusingClassFactory {
    private val queryInterface = interfaces(IID_IUNKNOWN, IID_ICLASSFACTORY)
    private val refCount = RefCount { 1 }
    private val createInstance = CreateInstance { _, _, _, ppv ->
        ppv.setPointer(0, null)
        CLASS_E_CLASSNOTAVAILABLE
    }
    private val lockServer = LockServer { _, _ -> S_OK }

    private val vtable = Memory(5L * Native.POINTER_SIZE).apply {
        listOf(queryInterface, refCount, refCount, createInstance, lockServer).forEachIndexed { index, method ->
            setPointer(index.toLong() * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(method))
        }
    }
    val self: Memory = Memory(Native.POINTER_SIZE.toLong()).apply { setPointer(0, vtable) }
}

internal fun interface CreateInstance : StdCallLibrary.StdCallCallback {
    fun invoke(self: Pointer, outer: Pointer?, riid: Pointer, ppv: Pointer): Int
}

internal fun interface LockServer : StdCallLibrary.StdCallCallback {
    fun invoke(self: Pointer, lock: Int): Int
}

private const val CLSID_CWMAUDIOAEC = "745057C7-F353-4F2D-A7EE-58434477730E"
private const val IID_ICLASSFACTORY = "00000001-0000-0000-C000-000000000046"
private const val CLSCTX_INPROC_SERVER = 1
private const val REGCLS_MULTIPLEUSE = 1
private const val CLASS_E_CLASSNOTAVAILABLE = 0x80040111.toInt()
