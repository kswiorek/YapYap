package org.yapyap.gui.platform

import org.yapyap.gui.screens.shell.inviteQrBitmap
import kotlin.test.Test
import kotlin.test.assertEquals

class QrCodeDecoderTest {
    @Test
    fun decodeQr_generatedInviteCode_decodesToTheInviteText() {
        val bitmap = inviteQrBitmap()
        val luminance = ByteArray(bitmap.dark.size) { index -> if (bitmap.dark[index]) 0 else 255.toByte() }
        assertEquals(bitmap.invite, decodeQr(luminance, bitmap.size, bitmap.size))
    }
}
