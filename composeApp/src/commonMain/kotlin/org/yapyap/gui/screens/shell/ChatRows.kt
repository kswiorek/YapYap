package org.yapyap.gui.screens.shell

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId

private const val GROUP_WINDOW_MS = 5 * 60 * 1000L

/**
 * Consecutive messages of one [author] shown under one header, or a single history gap, or a call
 * log line. A group with [startsUnread] opens with the NEW divider: its first message is the first
 * one unread.
 */
data class ChatGroup(
    val author: AccountId,
    val items: List<MessageDisplayItem>,
    val startsUnread: Boolean = false,
) {
    /**
     * LazyColumn keys must be unique. A gap shares its orphan message's id (it stands for that
     * message's missing predecessor), and a call line shares its id with nothing but itself, so
     * gap and call rows need prefixes of their own. A message group is keyed by its newest message: a page of
     * older messages merges in at a group's start, and a key that changed there would lose the list's scroll
     * anchor.
     */
    val key: String
        get() {
            return when (val first = items.first()) {
                is MessageDisplayItem.Gap -> "gap:${first.messageId}"
                is MessageDisplayItem.Call -> "call:${first.messageId}"
                else -> "grp:${items.last().messageId}"
            }
        }
}

/**
 * Discord-style grouping: messages join under one author header; a gap of more than five minutes,
 * another author or a day change starts a new group, and a history gap is a group of its own. A
 * reply starts a group too (it carries its quote above the header), and so does [firstUnread],
 * which the NEW divider precedes.
 *
 * A call log node that opens one of the [calls] is a group of its own, like a gap; every other call log
 * node is dropped, so with no [calls] all of them are. Dropped nodes take no part in grouping, so the
 * messages around them group as if they were not there.
 */
fun groupItems(
    items: List<MessageDisplayItem>,
    firstUnread: MessageId? = null,
    calls: Map<MessageId, CallLogSummary> = emptyMap(),
): List<ChatGroup> {
    val out = mutableListOf<ChatGroup>()
    var lastDayEpoch: Int? = null
    var current: MutableList<MessageDisplayItem>? = null
    var currentUnread = false
    var lastAt = 0L
    fun flush() {
        current?.let { out += ChatGroup(it.first().accountId, it, currentUnread) }
        current = null
        currentUnread = false
    }

    val tz = TimeZone.currentSystemDefault()
    for (item in items) {
        if (item is MessageDisplayItem.Call && item.messageId !in calls) continue
        val dayEpoch = item.timestamp.toLocalDateTime(tz).date.toEpochDays().toInt()
        if (dayEpoch != lastDayEpoch) {
            flush()
            lastDayEpoch = dayEpoch
        }
        if (item is MessageDisplayItem.Gap || item is MessageDisplayItem.Call) {
            flush()
            out += ChatGroup(item.accountId, listOf(item))
            continue
        }
        val at = item.timestamp.toEpochMilliseconds()
        val group = current
        val unread = item.messageId == firstUnread
        val isReply = item is MessageDisplayItem.Text && item.replyTo != null
        if (group != null && !unread && !isReply && item.accountId == group.first().accountId &&
            at - lastAt <= GROUP_WINDOW_MS
        ) {
            group += item
        } else {
            flush()
            current = mutableListOf(item)
            currentUnread = unread
        }
        lastAt = at
    }
    flush()
    return out
}

/**
 * The first message another account sent after [lastReadAtMillis], where the NEW divider goes; null
 * when nothing is unread or the room was never read (no baseline to divide at).
 */
fun firstUnreadId(items: List<MessageDisplayItem>, lastReadAtMillis: Long, localId: AccountId?): MessageId? {
    if (lastReadAtMillis <= 0L) return null
    return items.firstOrNull {
        it is MessageDisplayItem.Text && it.accountId != localId && it.timestamp.toEpochMilliseconds() > lastReadAtMillis
    }?.messageId
}
