package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.call.CallParticipant
import org.yapyap.orchestrator.runtime.call.SelfCallState
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.AccountId

/** What a tile of a call shows. */
sealed interface CallTileContent {
    /** The person's picture. */
    data object Person : CallTileContent

    data object Camera : CallTileContent

    /** A screen we watch; [poppedOut] is one that shows in a window of its own, not here. */
    data class Screen(val poppedOut: Boolean) : CallTileContent

    /** Our own share, with who watches it; what we send shows only while [previewed]. */
    data class OwnScreen(val watchers: Set<AccountId>, val previewed: Boolean) : CallTileContent
}

/** One tile of a call. [unwatched] is true where the person shares a screen that this device does not watch. */
data class CallTile(val participant: CallParticipant, val content: CallTileContent, val unwatched: Boolean) {
    /** Whether a picture moves in it, which gives it its full size. */
    val video: Boolean
        get() = when (content) {
            CallTileContent.Person -> false
            CallTileContent.Camera -> true
            is CallTileContent.Screen -> !content.poppedOut
            is CallTileContent.OwnScreen -> content.previewed
        }

    /** The video that can be made large, or shown in its own window; null for a tile without one. */
    val videoKey: CallVideoKey?
        get() = when (content) {
            CallTileContent.Person, is CallTileContent.OwnScreen -> null
            CallTileContent.Camera -> CallVideoKey(participant.account, SourceKind.CAMERA)
            is CallTileContent.Screen -> CallVideoKey(participant.account, SourceKind.SCREEN)
        }
}

/** What this device can and does show of a call's videos; nothing is watched from outside it. */
class CallTileOptions(
    /** Our state in this very call; null where this device is not in it. */
    val self: SelfCallState?,
    val localId: AccountId?,
    /** Whether this device shows cameras, and screens. */
    val cameras: Boolean,
    val screens: Boolean,
    val poppedOut: Set<CallVideoKey>,
    val previewOwnScreen: Boolean,
)

/**
 * The tiles of a call: one per person, showing their camera, else the screen we watch of them, else their picture. Who
 * has both has two tiles side by side, and our own share always has its own. Videos come first, then the order of
 * joining, so nothing moves when somebody speaks.
 */
fun callTiles(participants: List<CallParticipant>, options: CallTileOptions): List<CallTile> =
    participants.sortedBy { it.joinedAt }.flatMap { tilesOf(it, options) }.sortedByDescending { it.video }

private fun tilesOf(participant: CallParticipant, options: CallTileOptions): List<CallTile> {
    val self = options.self
    val account = participant.account
    val camera = self != null && options.cameras && participant.camera
    val own = account == options.localId
    val shares = options.screens && participant.streaming && !own
    val watched = shares && self != null && SourceKind.SCREEN in self.watching[account].orEmpty()
    val screen = when {
        watched -> CallTileContent.Screen(CallVideoKey(account, SourceKind.SCREEN) in options.poppedOut)
        own && self != null && SourceKind.SCREEN in self.published ->
            CallTileContent.OwnScreen(participant.watchers[SourceKind.SCREEN].orEmpty(), options.previewOwnScreen)

        else -> null
    }
    val contents = when {
        camera -> listOfNotNull(CallTileContent.Camera, screen)
        screen is CallTileContent.Screen -> listOf(screen)
        else -> listOfNotNull(CallTileContent.Person, screen)
    }
    return contents.mapIndexed { index, content ->
        CallTile(participant, content, unwatched = index == 0 && shares && !watched)
    }
}

/** The accounts whose cameras a call view shows: everyone's but ours. */
fun shownCameras(participants: List<CallParticipant>, localId: AccountId?): Set<AccountId> =
    participants.filter { it.camera && it.account != localId }.map { it.account }.toSet()
