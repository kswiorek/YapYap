package org.yapyap.gui.state

import org.yapyap.protocol.LocalSourceId
import org.yapyap.orchestrator.runtime.call.CallParticipant
import org.yapyap.orchestrator.runtime.call.SelfCallState
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.AccountId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

class CallTilesTest {
    private val me = AccountId("me")
    private val anna = AccountId("anna")
    private val ben = AccountId("ben")

    private fun participant(
        account: AccountId,
        joined: Long,
        camera: Boolean = false,
        streaming: Boolean = false,
        watchers: Set<AccountId> = emptySet(),
    ) = CallParticipant(
        account, Instant.fromEpochSeconds(joined), muted = false, deafened = false, camera, streaming,
        mapOf(SourceKind.SCREEN to watchers),
    )

    private fun options(
        watching: Set<AccountId> = emptySet(),
        sharing: Boolean = false,
        joined: Boolean = true,
        cameras: Boolean = true,
        poppedOut: Set<CallVideoKey> = emptySet(),
        preview: Boolean = false,
    ) = CallTileOptions(
        self = SelfCallState(
            muted = false,
            deafened = false,
            transmitting = true,
            published = if (sharing) mapOf(SourceKind.SCREEN to LocalSourceId(Uuid.random())) else emptyMap(),
            watching = watching.associateWith { setOf(SourceKind.SCREEN) },
            microphone = true,
        ).takeIf { joined },
        localId = me,
        cameras = cameras,
        screens = true,
        poppedOut = poppedOut,
        previewOwnScreen = preview,
    )

    private fun List<CallTile>.shown() = map { it.participant.account to it.content }

    @Test
    fun callTiles_cameraOrWatchedScreen_isThePersonsOnlyTile() {
        val tiles = callTiles(
            listOf(participant(anna, 1, camera = true), participant(ben, 2, streaming = true)),
            options(watching = setOf(ben)),
        )

        assertEquals(
            listOf(anna to CallTileContent.Camera, ben to CallTileContent.Screen(poppedOut = false)),
            tiles.shown(),
        )
    }

    @Test
    fun callTiles_cameraAndWatchedScreen_areTwoTilesSideBySide() {
        val tiles = callTiles(
            listOf(participant(anna, 1, camera = true, streaming = true), participant(ben, 2, camera = true)),
            options(watching = setOf(anna)),
        )

        assertEquals(
            listOf(
                anna to CallTileContent.Camera,
                anna to CallTileContent.Screen(poppedOut = false),
                ben to CallTileContent.Camera,
            ),
            tiles.shown(),
        )
    }

    @Test
    fun callTiles_unwatchedScreen_isOfferedOnThePersonsTile() {
        val tile = callTiles(listOf(participant(anna, 1, streaming = true)), options()).single()

        assertEquals(CallTileContent.Person, tile.content)
        assertTrue(tile.unwatched)
        assertNull(tile.videoKey)
    }

    @Test
    fun callTiles_ownShare_hasATileOfItsOwnWithItsWatchers() {
        val people = listOf(participant(me, 1, streaming = true, watchers = setOf(anna)))

        val tiles = callTiles(people, options(sharing = true))

        assertEquals(
            listOf(
                me to CallTileContent.Person,
                me to CallTileContent.OwnScreen(setOf(anna), previewed = false),
            ),
            tiles.shown(),
        )
        assertFalse(tiles.any { it.video || it.unwatched })
        assertTrue(callTiles(people, options(sharing = true, preview = true)).first().video)
    }

    @Test
    fun callTiles_poppedOutScreen_keepsATileWithoutItsVideo() {
        val key = CallVideoKey(anna, SourceKind.SCREEN)

        val tile = callTiles(
            listOf(participant(anna, 1, streaming = true)),
            options(watching = setOf(anna), poppedOut = setOf(key)),
        ).single()

        assertEquals(CallTileContent.Screen(poppedOut = true), tile.content)
        assertFalse(tile.video)
        assertEquals(key, tile.videoKey)
    }

    @Test
    fun callTiles_order_isVideosThenJoining() {
        val tiles = callTiles(
            listOf(participant(ben, 3, camera = true), participant(me, 2), participant(anna, 1)),
            options(),
        )

        assertEquals(listOf(ben, anna, me), tiles.map { it.participant.account })
    }

    @Test
    fun callTiles_outsideTheCallOrWithoutCameras_showsNoVideo() {
        val people = listOf(participant(anna, 1, camera = true, streaming = true))

        assertEquals(listOf(anna to CallTileContent.Person), callTiles(people, options(joined = false)).shown())
        assertEquals(listOf(anna to CallTileContent.Person), callTiles(people, options(cameras = false)).shown())
    }

    @Test
    fun shownCameras_everyonesButOurs() {
        val people = listOf(participant(me, 1, camera = true), participant(anna, 2, camera = true), participant(ben, 3))

        assertEquals(setOf(anna), shownCameras(people, me))
    }
}
