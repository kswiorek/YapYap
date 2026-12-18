package org.yapyap.gui.screens.shell

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlin.test.Test
import kotlin.test.assertEquals

class InviteQrTest {
    @Test
    fun inviteQr_encodedModules_decodeToTheInviteText() {
        val bitmap = inviteQrBitmap()
        val pixels = IntArray(bitmap.dark.size) { index ->
            if (bitmap.dark[index]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val result = QRCodeReader().decode(
            BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bitmap.size, bitmap.size, pixels))),
        )
        assertEquals(bitmap.invite, result.text)
    }
}
