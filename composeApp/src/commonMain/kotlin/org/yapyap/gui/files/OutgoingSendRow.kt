package org.yapyap.gui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.Undo
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapLinkShape
import org.yapyap.gui.components.yapClickable
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.markdown.DiscordMarkdownTransformer
import org.yapyap.gui.mentions.LocalReferenceNames
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.message.OutgoingSend
import org.yapyap.orchestrator.runtime.message.OutgoingSendState
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_dismiss
import yapyap.composeapp.generated.resources.chat_not_sent
import yapyap.composeapp.generated.resources.chat_retry
import yapyap.composeapp.generated.resources.sending_all_refused
import yapyap.composeapp.generated.resources.sending_cancel
import yapyap.composeapp.generated.resources.sending_file_progress
import yapyap.composeapp.generated.resources.sending_file_refused
import yapyap.composeapp.generated.resources.sending_preparing

/**
 * A send with files, shown in the message list until its message lands: its text, each file's
 * hashing progress or refusal, and Cancel while preparing or Retry and Dismiss once it failed.
 */
class OutgoingAction(val label: String, val icon: ImageVector, val onClick: () -> Unit)

@Composable
fun OutgoingSendRow(
    send: OutgoingSend,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val preparing = stringResource(Res.string.sending_preparing)
    val status: String
    val statusColor: Color
    val actions: List<OutgoingAction>
    when (val state = send.state) {
        OutgoingSendState.Preparing -> {
            status = preparing
            statusColor = colors.textMuted
            actions = listOf(
                OutgoingAction(
                    stringResource(Res.string.sending_cancel),
                    FontAwesomeIcons.Solid.Times,
                    onCancel
                )
            )
        }

        is OutgoingSendState.Sent -> {
            status = preparing
            statusColor = colors.textMuted
            actions = emptyList()
        }

        is OutgoingSendState.Failed -> {
            status = stringResource(
                Res.string.chat_not_sent,
                state.refusal?.let { RefusalText.sendText(it) } ?: stringResource(Res.string.sending_all_refused),
            )
            statusColor = colors.danger
            actions = listOf(
                OutgoingAction(stringResource(Res.string.chat_retry), FontAwesomeIcons.Solid.Undo, onRetry),
                OutgoingAction(stringResource(Res.string.chat_dismiss), FontAwesomeIcons.Solid.Times, onDismiss),
            )
        }
    }
    OutgoingRow(send.content, status, statusColor, actions, modifier) {
        send.files.forEach { file ->
            val refusal = file.refusal
            if (refusal != null) {
                BasicText(
                    stringResource(Res.string.sending_file_refused, file.fileName, RefusalText.sendText(refusal)),
                    style = yapType.bodyXs.copy(color = colors.danger),
                )
            } else {
                BasicText(
                    stringResource(
                        Res.string.sending_file_progress,
                        file.fileName,
                        formatBytes(file.hashedBytes),
                        formatBytes(file.totalBytes),
                    ),
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                )
            }
        }
    }
}

/**
 * The frame every message that has not landed yet shares: its [text] as plain text, optional
 * [details], then one [status] line with its [actions] (label and click).
 */
@Composable
fun OutgoingRow(
    text: String,
    status: String,
    statusColor: Color,
    actions: List<OutgoingAction>,
    modifier: Modifier = Modifier,
    details: @Composable ColumnScope.() -> Unit = {},
) {
    val colors = yapColors
    val references = LocalReferenceNames.current
    val preview =
        remember(text, references) { DiscordMarkdownTransformer.stripToPlain(text, references).take(PREVIEW_CHARS) }
    Row(modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.Top) {
        Spacer(Modifier.width(56.dp))
        Column(
            Modifier.weight(1f).background(colors.bgApp.copy(alpha = 0.4f)).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (preview.isNotEmpty()) {
                BasicText(preview, style = yapType.bodyMd.copy(color = colors.textSubtle))
            }
            details()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicText(status, style = yapType.bodyXs.copy(color = statusColor), modifier = Modifier.weight(1f))
                actions.forEach { action ->
                    Row(
                        Modifier.yapClickable(YapLinkShape) { action.onClick() }.padding(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(action.icon, null, Modifier.size(10.dp), colors.textLink)
                        Spacer(Modifier.width(4.dp))
                        BasicText(
                            action.label,
                            style = yapType.bodyXs.copy(color = colors.textLink),
                        )
                    }
                }
            }
        }
    }
}

private const val PREVIEW_CHARS = 500
