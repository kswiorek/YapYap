package org.yapyap.transport.webrtc.backend

import org.yapyap.transport.webrtc.types.SenderDegradation
import org.yapyap.transport.webrtc.types.SenderEncoding
import kotlin.test.Test
import kotlin.test.assertEquals

class SenderTuningTest {
    private fun share(encoding: SenderEncoding, connections: Int) =
        perConnectionBitrate(encoding, connections, minShareBps = 100_000)

    private fun encoding(maxBitrateBps: Int = 2_500_000, budgetBps: Int? = null) = SenderEncoding(
        codecs = listOf("video/H264"),
        maxBitrateBps = maxBitrateBps,
        maxFrameRate = 30,
        maxSize = null,
        keep = SenderDegradation.RESOLUTION,
        budgetBps = budgetBps,
    )

    @Test
    fun perConnectionBitrate_withoutBudget_returnsEncodingMax() =
        assertEquals(2_500_000, share(encoding(), connections = 4))

    @Test
    fun perConnectionBitrate_noConnections_returnsEncodingMax() =
        assertEquals(2_500_000, share(encoding(budgetBps = 6_000_000), connections = 0))

    @Test
    fun perConnectionBitrate_budgetSplitBelowMax_returnsShare() =
        assertEquals(2_000_000, share(encoding(budgetBps = 6_000_000), connections = 3))

    @Test
    fun perConnectionBitrate_budgetShareAboveMax_returnsMax() =
        assertEquals(2_500_000, share(encoding(budgetBps = 9_000_000), connections = 2))

    @Test
    fun perConnectionBitrate_crowdedBudget_returnsFloor() =
        assertEquals(100_000, share(encoding(budgetBps = 1_000_000), connections = 40))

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
