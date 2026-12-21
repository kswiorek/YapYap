package org.yapyap.gui.screens.shell

import org.yapyap.gui.screens.setup.Base64Encoder

/** A generated test invite and its QR modules scaled into one dark/light bitmap. */
class InviteQrBitmap(val invite: String, val size: Int, val dark: BooleanArray)

/** The invite QR used by the JVM and Android host tests: 300 bytes, quiet zone, [scale] pixels per module. */
fun inviteQrBitmap(scale: Int = 4): InviteQrBitmap =
    inviteQrBitmapFor(Base64Encoder.encode(ByteArray(300) { (it * 37).toByte() }), scale)

/** A bitmap of the QR for an already-encoded [invite] text. */
fun inviteQrBitmapFor(invite: String, scale: Int = 4): InviteQrBitmap {
    val modules = inviteQrModules(invite)
    val quiet = INVITE_QR_QUIET_MODULES
    val cells = modules.size + quiet * 2
    val size = cells * scale
    val dark = BooleanArray(size * size) { index ->
        val row = index / size / scale - quiet
        val col = index % size / scale - quiet
        row in modules.indices && col in modules.indices && modules[row][col]
    }
    return InviteQrBitmap(invite, size, dark)
}
