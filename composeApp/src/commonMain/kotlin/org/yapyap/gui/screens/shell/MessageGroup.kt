package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.state.MarkController
import org.yapyap.gui.state.RoomAccess
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.SearchTerms
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_date
import yapyap.composeapp.generated.resources.chat_date_at
import yapyap.composeapp.generated.resources.chat_new_divider
import yapyap.composeapp.generated.resources.chat_today_at
import yapyap.composeapp.generated.resources.chat_yesterday_at
import yapyap.composeapp.generated.resources.room_unknown_user
import yapyap.composeapp.generated.resources.time_am
import yapyap.composeapp.generated.resources.time_pm
import kotlin.time.Instant

/** What every message of a [surface] needs to draw itself. */
internal class MessageContext(
    val names: Map<AccountId, String>,
    val availability: Map<AccountId, AvailabilityLabel>,
    val localId: AccountId?,
    val roomNames: Map<RoomId, String>,
    val timestamps24h: Boolean,
    val quoteOf: (MessageId) -> Quote,
    val surface: MessageSurface = MessageSurface.Chat,
    /** The colour a space's roles give an author's name; authors without one keep the default. */
    val nameColours: Map<AccountId, Color> = emptyMap(),
    /** The words of the search whose result is drawn; marked in the text and file names. */
    val highlight: SearchTerms? = null,
    /** The message a jump just landed on: its row is tinted until the owner clears it. */
    val flashed: MessageId? = null,
    /** The room's calls, keyed by the call log node that opened each (empty where none are shown). */
    val calls: Map<MessageId, CallLogSummary> = emptyMap(),
    /** Publishes the user's reactions and pins; null where a surface offers neither. */
    val marks: MarkController? = null,
    /** What the local account may do in this room; the actions a surface offers follow it. */
    val access: RoomAccess = RoomAccess.NONE_SELECTED,
)

/** What a message can ask of the view around it; the callbacks a surface does not offer an action for keep their no-op defaults. */
internal class MessageCallbacks(
    val onAuthorClick: (AccountId) -> Unit,
    val onRoomRef: (RoomId) -> Unit,
    val onError: (String) -> Unit,
    /** Shows a neutral toast, such as the "coming in a later build" of a `Soon` action. */
    val onNotice: (String) -> Unit,
    /** Shows a message in its place: scrolls to it, or opens its chat or thread. */
    val onOpen: (MessageDisplayItem.Text) -> Unit,
    val onReply: (ReplyTarget) -> Unit = {},
    val onCreateThread: (rootId: MessageId, suggestedName: String) -> Unit = { _, _ -> },
    val onOpenThread: (rootId: MessageId, createName: String?) -> Unit = { _, _ -> },
)

/** One chat row: a run of messages from one author, each its own hover target, or a history gap. */
@Composable
internal fun MessageGroup(row: ChatGroup, context: MessageContext, callbacks: MessageCallbacks) {
    val first = row.items.first()
    if (first is MessageDisplayItem.Gap) {
        GapDivider()
        return
    }
    if (first is MessageDisplayItem.Call) {
        CallLogRow(
            first,
            call = context.calls[first.messageId],
            authorName = context.names[first.accountId] ?: stringResource(Res.string.room_unknown_user),
            localId = context.localId,
            timestamps24h = context.timestamps24h,
            modifier = Modifier.padding(top = 8.dp),
        )
        return
    }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        if (row.startsUnread) NewDivider()
        val messages = @Composable {
            Column {
                row.items.forEachIndexed { index, item ->
                    when (item) {
                        is MessageDisplayItem.Text -> MessageRow(item, showHeader = index == 0, context, callbacks)
                        is MessageDisplayItem.Unreadable -> UnreadableRow(item, showHeader = index == 0, context, callbacks)
                        // Call log lines are drawn with the call GUI (AV plan step 3.5).
                        is MessageDisplayItem.Gap, is MessageDisplayItem.Call -> Unit
                    }
                }
            }
        }
        // One selection per group: drag across its messages, copy with Ctrl+C. Touch has none: a long-press opens the
        // message's actions (Copy text among them), where a selection would start on the same gesture.
        if (touchInput()) messages() else SelectionContainer { messages() }
    }
}

/** Discord's NEW marker: a red rule across the chat with a red pill at its right end. */
@Composable
private fun NewDivider() {
    val colors = yapColors
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).height(1.dp).background(colors.danger))
        Box(
            Modifier.background(colors.danger, RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
        ) {
            BasicText(
                stringResource(Res.string.chat_new_divider),
                style = yapType.bodyXsMedium.copy(color = Color.White),
            )
        }
    }
}

/** Full Discord-style group stamp ("Today at 21:07"), localized via resources. */
@Composable
internal fun groupStampText(t: Instant, use24h: Boolean): String {
    val am = stringResource(Res.string.time_am)
    val pm = stringResource(Res.string.time_pm)
    val time = remember(t, use24h, am, pm) { formatTime(t, use24h, am, pm) }
    return when (dayOffset(t)) {
        0 -> stringResource(Res.string.chat_today_at, time)
        1 -> stringResource(Res.string.chat_yesterday_at, time)
        else -> {
            val local = t.toLocalDateTime(TimeZone.currentSystemDefault())
            val date = stringResource(
                Res.string.chat_date,
                local.day,
                stringResource(monthRes(local.month)),
                local.year,
            )
            stringResource(Res.string.chat_date_at, date, time)
        }
    }
}
