package org.yapyap.gui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_tray_remove
import yapyap.composeapp.generated.resources.tray_keep_copy

/** The chips of files picked or dropped but not sent yet, above the composer. */
@Composable
fun AttachTray(
    files: List<AttachedFile>,
    onKeepCopyChange: (key: String, keepCopy: Boolean) -> Unit,
    onRemove: (key: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        files.forEach { attached ->
            AttachChip(
                attached,
                onKeepCopyChange = { onKeepCopyChange(attached.key, it) },
                onRemove = { onRemove(attached.key) },
            )
        }
    }
}

@Composable
private fun AttachChip(
    attached: AttachedFile,
    onKeepCopyChange: (Boolean) -> Unit,
    onRemove: () -> Unit,
) {
    val colors = yapColors
    Row(
        Modifier.clip(RoundedCornerShape(YapRadius.sm)).background(colors.bgRaised)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // A long name gives way: what follows it keeps its width.
        BasicText(
            attached.file.name,
            style = yapType.bodySmMedium.copy(color = colors.textDefault),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        BasicText(
            formatBytes(attached.file.sizeBytes),
            style = yapType.bodyXs.copy(color = colors.textMuted),
            maxLines = 1,
        )
        YapSwitch(
            attached.keepCopy,
            onKeepCopyChange,
            // A copy-only file is always sent as a copy: there is nothing to choose.
            enabled = !attached.file.copyOnly,
            label = stringResource(Res.string.tray_keep_copy),
        )
        BasicText(
            stringResource(Res.string.tray_keep_copy),
            style = yapType.bodyXs.copy(color = colors.textMuted),
            maxLines = 1,
        )
        YapIconButton(
            FontAwesomeIcons.Solid.Times,
            stringResource(Res.string.desc_tray_remove, attached.file.name),
            onRemove,
            size = 14.dp,
            padding = 0.dp,
        )
    }
}
