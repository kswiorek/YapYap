package org.yapyap.gui.screens.shell

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId

private const val GROUP_WINDOW_MS = 5 * 60 * 1000L

/** Consecutive messages of one [author] shown under one header, or a single history gap. */
data class ChatGroup(val author: AccountId, val items: List<MessageDisplayItem>) {
    /**
     * LazyColumn keys must be unique. A gap shares its orphan message's id (it stands for that
     * message's missing predecessor), so gap rows need a prefix of their own.
     */
    val key: String
        get() {
            val first = items.first()
            return if (first is MessageDisplayItem.Gap) "gap:${first.messageId}" else "grp:${first.messageId}"
        }
}

/**
 * Discord-style grouping: messages join under one author header; a gap of more than five minutes,
 * another author or a day change starts a new group, and a history gap is a group of its own.
 */
fun groupItems(items: List<MessageDisplayItem>): List<ChatGroup> {
    val out = mutableListOf<ChatGroup>()
    var lastDayEpoch: Int? = null
    var current: MutableList<MessageDisplayItem>? = null
    var lastAt = 0L
    fun flush() {
        current?.let { out += ChatGroup(it.first().accountId, it) }
        current = null
    }

    val tz = TimeZone.currentSystemDefault()
    for (item in items) {
        val dayEpoch = item.timestamp.toLocalDateTime(tz).date.toEpochDays().toInt()
        if (dayEpoch != lastDayEpoch) {
            flush()
            lastDayEpoch = dayEpoch
        }
        if (item is MessageDisplayItem.Gap) {
            flush()
            out += ChatGroup(item.accountId, listOf(item))
            continue
        }
        val at = item.timestamp.toEpochMilliseconds()
        val group = current
        if (group != null && item.accountId == group.first().accountId && at - lastAt <= GROUP_WINDOW_MS) {
            group += item
        } else {
            flush()
            current = mutableListOf(item)
        }
        lastAt = at
    }
    flush()
    return out
}
