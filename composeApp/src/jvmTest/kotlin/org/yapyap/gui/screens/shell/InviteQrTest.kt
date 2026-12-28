package org.yapyap.gui.screens.shell

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.yapyap.gui.screens.setup.InviteCodec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class InviteQrTest {
    private fun decode(bitmap: InviteQrBitmap): String {
        val pixels = IntArray(bitmap.dark.size) { index ->
            if (bitmap.dark[index]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val source = RGBLuminanceSource(bitmap.size, bitmap.size, pixels)
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
    }

    @Test
    fun inviteQr_encodedModules_decodeToTheInviteText() {
        val bitmap = inviteQrBitmap()
        assertEquals(bitmap.invite, decode(bitmap))
    }

    @Test
    fun compressedInviteCode_qrDecodesAndCodecRoundTrips() {
        val bytes = ByteArray(400) { index -> ((index * 73 + index / 7 * 19) and 0xFF).toByte() }
        val code = InviteCodec.encode(bytes)
        val decoded = decode(inviteQrBitmapFor(code))
        assertEquals(code, decoded)
        assertContentEquals(bytes, InviteCodec.decode(decoded))
    }
}
