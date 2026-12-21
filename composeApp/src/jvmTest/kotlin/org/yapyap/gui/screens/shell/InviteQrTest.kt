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

    @Test
    fun compressedInviteCode_qrDecodesAndCodecRoundTrips() {
        val bytes = ByteArray(400) { index -> ((index * 73 + index / 7 * 19) and 0xFF).toByte() }
        val code = InviteCodec.encode(bytes)
        val bitmap = inviteQrBitmapFor(code)
        val pixels = IntArray(bitmap.dark.size) { index ->
            if (bitmap.dark[index]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val decoded = QRCodeReader().decode(
            BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bitmap.size, bitmap.size, pixels))),
        ).text
        assertEquals(code, decoded)
        assertContentEquals(bytes, InviteCodec.decode(decoded))
    }
}
