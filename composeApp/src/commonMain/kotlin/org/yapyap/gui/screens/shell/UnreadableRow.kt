package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem

/** A message this version cannot read: the author header and a placeholder, with no message actions. */
@Composable
internal fun UnreadableRow(
    item: MessageDisplayItem.Unreadable,
    showHeader: Boolean,
    context: MessageContext,
    callbacks: MessageCallbacks,
) {
    Box(Modifier.fillMaxWidth().padding(top = if (showHeader) 2.dp else 1.dp, bottom = 1.dp)) {
        MessageFrame(item, showHeader, active = false, context, callbacks) {
            MessageBody(
                item, context.names, callbacks.onRoomRef, callbacks.onError,
                Modifier.padding(top = 2.dp, end = 24.dp), context.roomNames,
            )
        }
    }
}
