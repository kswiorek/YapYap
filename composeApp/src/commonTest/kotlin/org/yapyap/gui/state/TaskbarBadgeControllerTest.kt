package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.session.TaskbarBadge
import org.yapyap.gui.session.TaskbarBadgeState
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.RoomPreview
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class TaskbarBadgeControllerTest {
    private val room =
        RoomDetails(
            RoomId(Uuid.random()),
            "General",
            RoomType.TEXT_CHANNEL,
            spaceId = null,
            archived = false,
            members = emptyList(),
            accessBits = emptySet(),
            hasNewerContent = false,
            directAccount = null,
            ownContent = false,
            othersContent = false,
            ownStart = false,
        )
    private val someone = AccountId("someone")

    private class RecordingTaskbarBadge : TaskbarBadge {
        val shown = mutableListOf<TaskbarBadgeState>()
        override fun show(state: TaskbarBadgeState) {
            shown += state
        }
    }

    private fun item(
        unread: Boolean = false,
        mention: Boolean = false,
        muted: Boolean = false,
        hidden: Boolean = false,
        details: RoomDetails = room,
        placement: RoomPlacement = RoomPlacement.MAIN,
    ) = RoomListItem(
        details = details,
        preview = RoomPreview(
            messageId = MessageId(Uuid.random()),
            senderAccountId = someone,
            timestamp = Instant.fromEpochMilliseconds(0),
            item = MessageDisplayItem.Text(
                MessageId(Uuid.random()),
                someone,
                Instant.fromEpochMilliseconds(0),
                "hi",
                emptyList()
            ),
        ),
        pinned = false,
        muted = muted,
        hidden = hidden,
        unread = unread,
        mentions = if (mention) 1 else 0,
        title = "General",
        placement = placement,
    )

    @Test
    fun taskbarBadgeFor_noRooms_isNone() {
        assertEquals(TaskbarBadgeState.None, taskbarBadgeFor(emptyList()))
    }

    @Test
    fun taskbarBadgeFor_unreadOnly_isDot() {
        assertEquals(TaskbarBadgeState.Dot, taskbarBadgeFor(listOf(item(unread = true))))
    }

    @Test
    fun taskbarBadgeFor_mentionsInTwoRooms_countsBoth() {
        val items = listOf(item(unread = true, mention = true), item(mention = true), item())
        assertEquals(TaskbarBadgeState.Count(2), taskbarBadgeFor(items))
    }

    @Test
    fun taskbarBadgeFor_mentionInMutedRoom_isIgnored() {
        assertEquals(TaskbarBadgeState.None, taskbarBadgeFor(listOf(item(mention = true, muted = true))))
    }

    @Test
    fun taskbarBadgeFor_unreadInMutedRoom_isIgnored() {
        assertEquals(TaskbarBadgeState.None, taskbarBadgeFor(listOf(item(unread = true, muted = true))))
    }

    @Test
    fun taskbarBadgeFor_unreadAndMentionOffMain_isIgnored() {
        val items = listOf(RoomPlacement.OTHERS, RoomPlacement.BLOCKED, RoomPlacement.HIDDEN)
            .map { item(unread = true, mention = true, placement = it) }
        assertEquals(TaskbarBadgeState.None, taskbarBadgeFor(items))
    }

    private fun spaceRoom(
        unread: Boolean = false,
        mention: Boolean = false,
        muted: Boolean = false,
        hidden: Boolean = false
    ) = item(unread, mention, muted, hidden, room.copy(spaceId = SpaceId(RoomId(Uuid.random()))))

    @Test
    fun taskbarBadgeFor_unreadSpaceRoom_isDot() {
        assertEquals(TaskbarBadgeState.Dot, taskbarBadgeFor(listOf(spaceRoom(unread = true))))
    }

    @Test
    fun taskbarBadgeFor_mentionInSpaceRoomAndStandaloneRoom_countsBoth() {
        assertEquals(
            TaskbarBadgeState.Count(2),
            taskbarBadgeFor(listOf(item(mention = true), spaceRoom(mention = true)))
        )
    }

    @Test
    fun taskbarBadgeFor_unreadInMutedSpaceRoom_isIgnored() {
        assertEquals(TaskbarBadgeState.None, taskbarBadgeFor(listOf(spaceRoom(unread = true, muted = true))))
    }

    @Test
    fun taskbarBadgeFor_mentionInHiddenSpaceRoom_isIgnored() {
        assertEquals(TaskbarBadgeState.None, taskbarBadgeFor(listOf(spaceRoom(mention = true, hidden = true))))
    }

    @Test
    fun start_showsEachDistinctStateAndClearsWhenCancelled() = runTest {
        val items = MutableStateFlow<List<RoomListItem>>(emptyList())
        val badge = RecordingTaskbarBadge()
        TaskbarBadgeController(backgroundScope, items, badge).start()
        runCurrent()
        items.value = listOf(item(unread = true))
        runCurrent()
        items.value = listOf(item(unread = true, mention = true))
        runCurrent()
        items.value = listOf(item(mention = true), item(mention = true))
        runCurrent()
        assertEquals(
            listOf(
                TaskbarBadgeState.None,
                TaskbarBadgeState.Dot,
                TaskbarBadgeState.Count(1),
                TaskbarBadgeState.Count(2),
            ),
            badge.shown,
        )
    }
}
