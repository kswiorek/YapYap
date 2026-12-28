package org.yapyap.transport.webrtc.backend

import org.yapyap.transport.webrtc.types.SenderDegradation
import org.yapyap.transport.webrtc.types.SenderEncoding
import kotlin.test.Test
import kotlin.test.assertEquals

class SenderTuningTest {
    private val encoding = SenderEncoding(
        codecs = listOf("video/H264"),
        maxBitrateBps = 2_500_000,
        maxFrameRate = 30,
        keep = SenderDegradation.RESOLUTION,
    )

    private fun share(budgetBps: Int?, senders: Int, encoding: SenderEncoding = this.encoding) =
        bitrateShare(encoding, budgetBps, senders, minBps = 30_000)

    @Test
    fun bitrateShare_withoutBudget_returnsEncodingMax() =
        assertEquals(2_500_000, share(budgetBps = null, senders = 4))

    @Test
    fun bitrateShare_noSenders_returnsEncodingMax() =
        assertEquals(2_500_000, share(budgetBps = 6_000_000, senders = 0))

    @Test
    fun bitrateShare_budgetSplitBelowMax_returnsShare() =
        assertEquals(2_000_000, share(budgetBps = 6_000_000, senders = 3))

    @Test
    fun bitrateShare_budgetShareAboveMax_returnsMax() =
        assertEquals(2_500_000, share(budgetBps = 9_000_000, senders = 2))

    @Test
    fun bitrateShare_crowdedBudget_returnsFloor() =
        assertEquals(30_000, share(budgetBps = 1_000_000, senders = 40))

    @Test
    fun bitrateShare_viewerTakesLessThanTheFloor_returnsFloor() {
        // A viewer's 100 kbit/s, split between the four videos they watch.
        val limited = encoding.copy(maxBitrateBps = 25_000)
        assertEquals(30_000, share(budgetBps = null, senders = 1, limited))
        assertEquals(30_000, share(budgetBps = 6_000_000, senders = 1, limited))
    }

    @Test
    fun preferredCodecOrder_preferredMimes_putsThemFirstInPreferenceOrder() {
        val offered = listOf("video/VP8", "video/rtx", "video/H264", "video/VP9")
        val ordered = preferredCodecOrder(offered, listOf("video/vp9", "video/H264")) { it }
        assertEquals(listOf("video/VP9", "video/H264", "video/VP8", "video/rtx"), ordered)
    }

    @Test
    fun preferredCodecOrder_noneOffered_keepsOfferedOrder() {
        val offered = listOf("video/VP8", "video/VP9")
        assertEquals(offered, preferredCodecOrder(offered, listOf("video/AV1")) { it })
    }
}
