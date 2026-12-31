package org.yapyap.gui.desktop

import com.sun.jna.Function
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary

/** `NOTIFYICONDATAW`. */
@Structure.FieldOrder(
    "cbSize", "hWnd", "uID", "uFlags", "uCallbackMessage", "hIcon", "szTip", "dwState", "dwStateMask", "szInfo",
    "uVersion", "szInfoTitle", "dwInfoFlags", "guidItem", "hBalloonIcon",
)
class NotifyIconData : Structure() {
    @JvmField
    var cbSize: Int = 0

    @JvmField
    var hWnd: Pointer? = null

    @JvmField
    var uID: Int = 0

    @JvmField
    var uFlags: Int = 0

    @JvmField
    var uCallbackMessage: Int = 0

    @JvmField
    var hIcon: Pointer? = null

    @JvmField
    var szTip: CharArray = CharArray(128)

    @JvmField
    var dwState: Int = 0

    @JvmField
    var dwStateMask: Int = 0

    @JvmField
    var szInfo: CharArray = CharArray(256)

    @JvmField
    var uVersion: Int = 0

    @JvmField
    var szInfoTitle: CharArray = CharArray(64)

    @JvmField
    var dwInfoFlags: Int = 0

    @JvmField
    var guidItem: ByteArray = ByteArray(16)

    @JvmField
    var hBalloonIcon: Pointer? = null
}

@Suppress("FunctionName")
interface TrayShell32 : StdCallLibrary {
    fun Shell_NotifyIconW(message: Int, data: NotifyIconData): Boolean
}

@Suppress("FunctionName")
interface TrayUser32 : StdCallLibrary {
    fun FindWindowExW(parent: Pointer?, after: Pointer?, className: WString, title: WString?): Pointer?

    fun GetWindowThreadProcessId(window: Pointer, processId: IntByReference): Int
}

private val shell32 by lazy { Native.load("shell32", TrayShell32::class.java) }
private val user32 by lazy { Native.load("user32", TrayUser32::class.java) }

private const val NIM_MODIFY = 1
private const val NIF_INFO = 0x10
private const val NIIF_INFO = 0x1
private const val NIIF_NOSOUND = 0x10

/** The class of the hidden window that all of AWT's tray icons belong to. */
private const val AWT_TRAY_WINDOW = "SunAwtTrayIcon"

/**
 * A balloon of AWT's tray icon [iconId] as [java.awt.TrayIcon.displayMessage] shows it, but without Windows' sound, which AWT
 * can't leave out. False when Windows did not take it.
 */
internal fun showSilentWindowsBalloon(iconId: Int, title: String, body: String): Boolean {
    val window = awtTrayWindow() ?: return false
    val data = NotifyIconData().apply {
        cbSize = size()
        hWnd = window
        uID = iconId
        uFlags = NIF_INFO
        // An empty text would take a balloon away.
        putText(szInfo, body.ifEmpty { " " })
        putText(szInfoTitle, title)
        dwInfoFlags = NIIF_INFO or NIIF_NOSOUND
    }
    return shell32.Shell_NotifyIconW(NIM_MODIFY, data)
}

/** Other Java programs have a window of that class too. */
private fun awtTrayWindow(): Pointer? {
    val ownId = ProcessHandle.current().pid().toInt()
    val processId = IntByReference()
    return generateSequence(user32.FindWindowExW(null, null, WString(AWT_TRAY_WINDOW), null)) {
        user32.FindWindowExW(null, it, WString(AWT_TRAY_WINDOW), null)
    }.firstOrNull { window ->
        user32.GetWindowThreadProcessId(window, processId)
        processId.value == ownId
    }
}

/** Puts as much of [text] into [target] as fits with the zero that ends it, and no half of a surrogate pair. */
internal fun putText(target: CharArray, text: String) {
    var length = minOf(text.length, target.size - 1)
    if (length in 1..<text.length && text[length - 1].isHighSurrogate()) length--
    text.toCharArray(target, 0, 0, length)
    target[length] = '\u0000'
}

/**
 * The notification [java.awt.TrayIcon.displayMessage] shows on macOS, but without the sound, which AWT always sets. It
 * goes to the same notification center, whose delegate, set by AWT's icon, lets it show while the app is in front.
 */
internal fun showSilentMacNotification(title: String, body: String): Boolean {
    val pool = objc("objc_autoreleasePoolPush").invokePointer(arrayOf<Any?>())
    try {
        val center = send(objcClass("NSUserNotificationCenter"), "defaultUserNotificationCenter") ?: return false
        val created = send(objcClass("NSUserNotification"), "new") ?: return false
        val notification = send(created, "autorelease") ?: return false
        send(notification, "setTitle:", nsString(title))
        send(notification, "setInformativeText:", nsString(body))
        send(center, "deliverNotification:", notification)
        return true
    } finally {
        objc("objc_autoreleasePoolPop").invokeVoid(arrayOf(pool))
    }
}

private val objcRuntime: NativeLibrary by lazy { NativeLibrary.getInstance("objc") }

private fun objc(name: String): Function = objcRuntime.getFunction(name)

private fun objcClass(name: String): Pointer =
    objc("objc_getClass").invokePointer(arrayOf(name)) ?: error("macOS has no $name")

private fun send(receiver: Pointer, selector: String, vararg args: Any): Pointer? {
    val name = objc("sel_registerName").invokePointer(arrayOf(selector))
    return objc("objc_msgSend").invokePointer(arrayOf(receiver, name, *args))
}

private fun nsString(text: String): Pointer {
    // Ends with a zero, as stringWithUTF8String: reads it.
    val utf8 = text.encodeToByteArray() + 0
    return send(objcClass("NSString"), "stringWithUTF8String:", utf8) ?: error("The text is no valid UTF-8")
}
