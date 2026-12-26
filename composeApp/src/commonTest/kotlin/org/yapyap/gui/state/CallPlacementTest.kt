package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals

class CallPlacementTest {
    private val wide = 1000f
    private val narrow = 699f

    private fun room(
        voiceChannel: Boolean = false,
        live: Boolean = true,
        joined: Boolean = true,
        chosen: CallLayout? = null,
        chatAsked: Boolean = false,
    ) = CallRoom(voiceChannel, live, joined, chosen, chatAsked)

    @Test
    fun callPlacement_joined_defaultsToSplitInARoomAndFullInAVoiceChannel() {
        assertEquals(CallPlacement.SPLIT, callPlacement(room(), wide))
        assertEquals(CallPlacement.FULL, callPlacement(room(voiceChannel = true), wide))
    }

    @Test
    fun callPlacement_chosenLayout_overridesTheDefault() {
        assertEquals(CallPlacement.FULL, callPlacement(room(chosen = CallLayout.FULL), wide))
        assertEquals(CallPlacement.SPLIT, callPlacement(room(voiceChannel = true, chosen = CallLayout.SPLIT), wide))
    }

    @Test
    fun callPlacement_notJoined_isABarAndAVoiceChannelsFullView() {
        assertEquals(CallPlacement.BAR, callPlacement(room(joined = false), wide))
        assertEquals(CallPlacement.FULL, callPlacement(room(voiceChannel = true, joined = false, live = false), wide))
    }

    @Test
    fun callPlacement_noCall_isNothing() {
        assertEquals(CallPlacement.NONE, callPlacement(room(live = false, joined = false), wide))
    }

    @Test
    fun callPlacement_tooNarrowForBoth_showsOneAtATime() {
        assertEquals(CallPlacement.FULL, callPlacement(room(chosen = CallLayout.SPLIT), narrow))
        assertEquals(CallPlacement.BAR, callPlacement(room(chatAsked = true), narrow))
        assertEquals(CallPlacement.SPLIT, callPlacement(room(chatAsked = true), wide))
    }

    @Test
    fun splitCallWidth_anyShare_leavesBothTheirLeastWidth() {
        assertEquals(800f, splitCallWidth(1200f, 2f / 3), 0.1f)
        assertEquals(400f, splitCallWidth(700f, 2f / 3), 0.1f)
        assertEquals(1600f, splitCallWidth(2000f, 0.95f), 0.1f)
    }
}
