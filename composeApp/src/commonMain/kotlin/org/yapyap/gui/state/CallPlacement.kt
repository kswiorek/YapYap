package org.yapyap.gui.state

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** How a room shows its call: beside its chat, or in place of it. */
@Serializable
enum class CallLayout {
    @SerialName("split")
    SPLIT,

    @SerialName("full")
    FULL,
}

/** What of a call the open room shows. */
enum class CallPlacement {
    /** The chat alone. */
    NONE,

    /** The chat, under a slim bar that joins the call or returns to its view. */
    BAR,

    /** The chat beside the call view. */
    SPLIT,

    /** The call view in place of the chat. */
    FULL,
}

/** The least widths, in dp, of a chat and a call view beside each other. */
const val SPLIT_CHAT_MIN = 300f
const val SPLIT_CALL_MIN = 400f

/** What part of the width a split's call view may take. */
val SPLIT_CALL_SHARE = 0.4f..0.8f

/** The open room, as [callPlacement] sees it. */
class CallRoom(
    val voiceChannel: Boolean,
    /** Anyone is in its call. */
    val live: Boolean,
    /** This device is in its call. */
    val joined: Boolean,
    /** What the user chose for this room; null for the default of its kind. */
    val chosen: CallLayout?,
    /** Where only one of the two fits: the user went to the chat. */
    val chatAsked: Boolean,
) {
    /** The room has a call view: a voice channel always, another room while this device is in its call. */
    val viewed: Boolean get() = voiceChannel || joined
}

/** Where the call of [room] shows in a pane of [width] dp. A room without a call view keeps its chat to itself. */
fun callPlacement(room: CallRoom, width: Float): CallPlacement {
    if (!room.viewed) return if (room.live) CallPlacement.BAR else CallPlacement.NONE
    val layout = room.chosen ?: if (room.voiceChannel) CallLayout.FULL else CallLayout.SPLIT
    return when {
        !splitFits(width) -> if (room.chatAsked) CallPlacement.BAR else CallPlacement.FULL
        layout == CallLayout.SPLIT -> CallPlacement.SPLIT
        else -> CallPlacement.FULL
    }
}

/** Whether a chat and a call view fit beside each other in [width] dp. */
fun splitFits(width: Float): Boolean = width >= SPLIT_CHAT_MIN + SPLIT_CALL_MIN

/** The call view's width in a split pane of [width] dp when it should take [share] of it. */
fun splitCallWidth(width: Float, share: Float): Float =
    (width * share.coerceIn(SPLIT_CALL_SHARE)).coerceIn(SPLIT_CALL_MIN, width - SPLIT_CHAT_MIN)
