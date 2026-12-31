package org.yapyap.gui.platform

import org.yapyap.gui.session.runGuarded
import java.awt.datatransfer.Clipboard
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

private const val PNG = "image/png"

/** How long the program that holds the picture may take before it sends anything, and between two pieces of it. */
private const val ANSWER_TIMEOUT_MS = 10_000

/**
 * The PNG on [clipboard], from a program that takes its time. JBR's Wayland clipboard waits only 100 ms for an answer,
 * and a program often encodes a picture only when asked, which takes longer for a large screenshot. Neither AWT nor JBR
 * lets that wait be changed, so this goes through JBR's own classes, which the build opens to us
 * (`waylandScaleSyncJvmArgs`). Null on any other clipboard, without a PNG, and when it can't be read.
 */
internal fun readSlowWaylandPicture(clipboard: Clipboard): BufferedImage? = runGuarded {
    val type = clipboard.javaClass
    if (type.name != "sun.awt.wl.WLClipboard") return@runGuarded null
    val held = type.getDeclaredField("clipboardDataOfferedToUs").apply { isAccessible = true }
    // As JBR does: the reference keeps the offer alive when something else is copied meanwhile.
    val offer = synchronized(clipboard) {
        held.get(clipboard)?.also { it.javaClass.getMethod("ref").apply { isAccessible = true }.invoke(it) }
    } ?: return@runGuarded null
    val offerType = offer.javaClass
    try {
        val mimes = offerType.getMethod("getMimes").apply { isAccessible = true }.invoke(offer) as List<*>
        if (PNG !in mimes) return@runGuarded null
        val id = offerType.getDeclaredField("nativePtr").apply { isAccessible = true }.getLong(offer)
        val pipe = offerType.getDeclaredMethod("openReceivePipe", Long::class.java, String::class.java)
            .apply { isAccessible = true }.invoke(null, id, PNG) as Int
        val png = Class.forName("sun.awt.wl.WLDataDevice")
            .getDeclaredMethod("readAllBytesFromFd", Int::class.java, Int::class.java)
            .apply { isAccessible = true }.invoke(null, pipe, ANSWER_TIMEOUT_MS) as ByteArray
        ImageIO.read(ByteArrayInputStream(png))
    } finally {
        offerType.getMethod("unref").apply { isAccessible = true }.invoke(offer)
    }
}.getOrNull()
