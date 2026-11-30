package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Plus
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.isConfirmKeyPress
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_composer_hint
import yapyap.composeapp.generated.resources.desc_attach

/** How far past [ChatComposer]'s `maxBytes` the field still takes input, so an over-long paste shows its count in red. */
private const val OVERFLOW_SLACK_BYTES = 512

/** One line of the composer: the attach button takes this height so it centres on the first line. */
private val LineHeight = 24.dp

/**
 * The message input with its attach button and byte counter. [onSend] fires on Enter (or
 * Ctrl/Cmd+Enter when [sendWithEnter] is off); Shift+Enter inserts a newline.
 */
@Composable
fun ChatComposer(
    value: String,
    onValueChange: (String) -> Unit,
    title: String,
    maxBytes: Int,
    showCharCount: Boolean,
    sendWithEnter: Boolean,
    onSend: () -> Unit,
    onAttach: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    Row(
        modifier.clip(RoundedCornerShape(YapRadius.sm))
            .background(colors.bgSurface)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        YapIconButton(
            FontAwesomeIcons.Solid.Plus,
            stringResource(Res.string.desc_attach),
            onAttach,
            Modifier.padding(end = 8.dp).size(LineHeight),
            tint = colors.textMuted,
            padding = 0.dp,
        )
        BasicTextField(
            value = value,
            onValueChange = {
                if (it.encodeToByteArray().size <= maxBytes + OVERFLOW_SLACK_BYTES) onValueChange(it)
            },
            modifier = Modifier.weight(1f).heightIn(min = LineHeight, max = 160.dp)
                .onPreviewKeyEvent { ev ->
                    // Key-down only: press and release would both send. Numpad Enter is its own key.
                    if (ev.type != KeyEventType.KeyDown || !isConfirmKeyPress(ev.key)) return@onPreviewKeyEvent false
                    val send = if (sendWithEnter) !ev.isShiftPressed else ev.isCtrlPressed || ev.isMetaPressed
                    if (send) onSend()
                    send
                },
            textStyle = yapType.bodyMd.copy(color = colors.textDefault),
            cursorBrush = SolidColor(colors.textDefault),
            decorationBox = { inner ->
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) {
                        BasicText(
                            stringResource(Res.string.chat_composer_hint, title),
                            style = yapType.bodyMd.copy(color = colors.textPlaceholder),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                }
            },
        )
        val used = value.encodeToByteArray().size
        if (showCharCount && used > maxBytes * 0.9) {
            BasicText(
                "$used / $maxBytes",
                style = yapType.bodyXs.copy(color = if (used > maxBytes) colors.danger else colors.textMuted),
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}
