package org.yapyap.transport.webrtc.backend

import org.yapyap.transport.webrtc.types.SenderDegradation
import org.yapyap.transport.webrtc.types.SenderEncoding
import kotlin.test.Test
import kotlin.test.assertEquals

class SenderTuningTest {
    private fun share(encoding: SenderEncoding, senders: Int) = bitrateShare(encoding, senders, minBps = 30_000)

    private fun encoding(maxBitrateBps: Int = 2_500_000, budgetBps: Int? = null) = SenderEncoding(
        codecs = listOf("video/H264"),
        maxBitrateBps = maxBitrateBps,
        maxFrameRate = 30,
        maxSize = null,
        keep = SenderDegradation.RESOLUTION,
        budgetBps = budgetBps,
    )

    @Test
    fun bitrateShare_withoutBudget_returnsEncodingMax() =
        assertEquals(2_500_000, share(encoding(), senders = 4))

    @Test
    fun bitrateShare_noSenders_returnsEncodingMax() =
        assertEquals(2_500_000, share(encoding(budgetBps = 6_000_000), senders = 0))

    @Test
    fun bitrateShare_budgetSplitBelowMax_returnsShare() =
        assertEquals(2_000_000, share(encoding(budgetBps = 6_000_000), senders = 3))

    @Test
    fun bitrateShare_budgetShareAboveMax_returnsMax() =
        assertEquals(2_500_000, share(encoding(budgetBps = 9_000_000), senders = 2))

    @Test
    fun bitrateShare_crowdedBudget_returnsFloor() =
        assertEquals(30_000, share(encoding(budgetBps = 1_000_000), senders = 40))

    @Test
    fun bitrateShare_viewerTakesLessThanTheFloor_returnsFloor() {
        // A viewer's 100 kbit/s, split between the four videos they watch.
        assertEquals(30_000, share(encoding(maxBitrateBps = 25_000), senders = 1))
        assertEquals(30_000, share(encoding(maxBitrateBps = 25_000, budgetBps = 6_000_000), senders = 1))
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
