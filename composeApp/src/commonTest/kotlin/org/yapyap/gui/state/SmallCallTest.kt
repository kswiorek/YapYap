package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.call.CallParticipant
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.envelopes.SourceKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

class SmallCallTest {
    private val me = AccountId("me")
    private val anna = AccountId("anna")
    private val ben = AccountId("ben")

    private fun tile(account: AccountId, content: CallTileContent) = CallTile(
        CallParticipant(
            account, Instant.fromEpochSeconds(1), muted = false, deafened = false, camera = true, streaming = true,
            emptyMap(),
        ),
        content,
        unwatched = false,
    )

    private fun camera(account: AccountId) = tile(account, CallTileContent.Camera)
    private fun screen(account: AccountId, poppedOut: Boolean = false) =
        tile(account, CallTileContent.Screen(poppedOut))

    private val all = listOf(camera(me), camera(anna), camera(ben), screen(ben))

    @Test
    fun smallVideo_focusedVideo_winsOverAScreen() {
        val focused = CallVideoKey(anna, SourceKind.CAMERA)

        assertEquals(focused, smallVideo(all, focused, talker = ben, localId = me))
    }

    @Test
    fun smallVideo_watchedScreen_winsOverTheTalker() {
        assertEquals(CallVideoKey(ben, SourceKind.SCREEN), smallVideo(all, null, talker = anna, localId = me))
    }

    @Test
    fun smallVideo_poppedOutScreen_isLeftToItsOwnWindow() {
        val tiles = listOf(camera(anna), screen(ben, poppedOut = true))

        assertEquals(
            CallVideoKey(anna, SourceKind.CAMERA),
            smallVideo(tiles, CallVideoKey(ben, SourceKind.SCREEN), talker = null, localId = me),
        )
    }

    @Test
    fun smallVideo_camerasOnly_followsTheTalker() {
        val tiles = listOf(camera(me), camera(anna), camera(ben))

        assertEquals(CallVideoKey(ben, SourceKind.CAMERA), smallVideo(tiles, null, talker = ben, localId = me))
        assertEquals(CallVideoKey(anna, SourceKind.CAMERA), smallVideo(tiles, null, talker = null, localId = me))
    }

    @Test
    fun smallVideo_onlyOurCamera_isShown() {
        assertEquals(CallVideoKey(me, SourceKind.CAMERA), smallVideo(listOf(camera(me)), null, null, me))
    }

    @Test
    fun smallVideo_noVideo_isNull() {
        assertNull(smallVideo(listOf(tile(anna, CallTileContent.Person)), null, talker = anna, localId = me))
    }

    @Test
    fun moved_pastTheEdge_staysInside() {
        val spot = SmallCallSpot(0.5f, 0.5f)

        assertEquals(SmallCallSpot(0.75f, 0.25f), spot.moved(100f, -50f, freeWidth = 400f, freeHeight = 200f))
        assertEquals(SmallCallSpot(1f, 0f), spot.moved(900f, -900f, freeWidth = 400f, freeHeight = 200f))
    }

    @Test
    fun moved_noRoomToMove_keepsTheSpot() {
        val spot = SmallCallSpot(0.5f, 0.5f)

        assertEquals(spot, spot.moved(10f, 10f, freeWidth = 0f, freeHeight = -20f))
    }

    @Test
    fun smallCallSize_turnedVideo_keepsTheArea() {
        val (wideWidth, wideHeight) = smallCallSize(16f / 9, 320f * 180)
        val (tallWidth, tallHeight) = smallCallSize(9f / 16, 320f * 180)

        assertEquals(320f, wideWidth, 0.1f)
        assertEquals(180f, wideHeight, 0.1f)
        assertEquals(180f, tallWidth, 0.1f)
        assertEquals(320f, tallHeight, 0.1f)
    }
}
