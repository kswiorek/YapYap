package org.yapyap.gui.state

/**
 * Whether the user has the newest messages of an open chat before their eyes, which is what marks them as read. A chat
 * that only happens to be open, behind another window or away from its end, is not read.
 *
 * @param inView the chat is on screen, in the focused window with nothing over it.
 * @param atPresent the loaded page reaches the newest message.
 * @param pinnedToEnd the list is scrolled to its end.
 * @param laidOut the list shows messages at all.
 * @param jumping a jump to another message has not arrived there yet.
 */
internal fun seesNewest(
    inView: Boolean,
    atPresent: Boolean,
    pinnedToEnd: Boolean,
    laidOut: Boolean,
    jumping: Boolean,
): Boolean = inView && atPresent && pinnedToEnd && laidOut && !jumping
