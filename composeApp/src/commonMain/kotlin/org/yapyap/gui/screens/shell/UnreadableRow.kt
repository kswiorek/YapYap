package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapAvatar
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.room_unknown_user

/** A message this version cannot read: the author header and a placeholder, with no message actions. */
@Composable
internal fun UnreadableRow(
    item: MessageDisplayItem.Unreadable,
    showHeader: Boolean,
    context: MessageContext,
    callbacks: MessageCallbacks,
) {
    val name = context.names[item.accountId] ?: stringResource(Res.string.room_unknown_user)
    Row(Modifier.fillMaxWidth().padding(top = if (showHeader) 2.dp else 1.dp, bottom = 1.dp)) {
        Box(Modifier.width(56.dp), contentAlignment = Alignment.TopCenter) {
            DisableSelection { if (showHeader) YapAvatar(item.accountId, name, size = 40.dp) }
        }
        Column(Modifier.weight(1f)) {
            if (showHeader) {
                DisableSelection { MessageHeader(item.accountId, item.timestamp, name, context, callbacks) }
            }
            MessageBody(
                item, context.names, callbacks.onRoomRef, callbacks.onError,
                Modifier.padding(top = 2.dp, end = 24.dp), context.roomNames,
            )
        }
    }
}
