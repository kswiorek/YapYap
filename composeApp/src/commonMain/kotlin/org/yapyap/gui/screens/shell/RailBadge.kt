package org.yapyap.gui.screens.shell

import org.yapyap.gui.state.SpaceListItem

/** What a rail icon shows about the rooms behind it: an unread dot and a count of rooms with a mention. */
data class RailBadge(val unread: Boolean, val mentions: Int)

/** Sums the unmuted, unhidden rooms of [spaces]; muted and hidden rooms never raise a badge. */
fun railBadge(spaces: List<SpaceListItem>): RailBadge {
    val rooms = spaces.flatMap { it.rooms }.filter { !it.hidden && !it.item.muted }
    return RailBadge(unread = rooms.any { it.item.unread }, mentions = rooms.count { it.item.mentionDot })
}
