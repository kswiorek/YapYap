package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Check
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.WIDE_DIALOG_WIDTH
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapChipChoice
import org.yapyap.gui.components.YapModal
import org.yapyap.gui.prefs.ViewerData
import org.yapyap.gui.prefs.ViewerFrameRate
import org.yapyap.gui.prefs.ViewerLimit
import org.yapyap.gui.prefs.ViewerSize
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_limit_as_shared
import yapyap.composeapp.generated.resources.call_limit_body
import yapyap.composeapp.generated.resources.call_limit_data
import yapyap.composeapp.generated.resources.call_limit_data_desc
import yapyap.composeapp.generated.resources.call_limit_data_hour
import yapyap.composeapp.generated.resources.call_limit_data_none
import yapyap.composeapp.generated.resources.call_limit_done
import yapyap.composeapp.generated.resources.call_limit_title
import yapyap.composeapp.generated.resources.call_share_fps
import yapyap.composeapp.generated.resources.call_share_frame_rate
import yapyap.composeapp.generated.resources.call_share_resolution

/**
 * The most [name] is sent of our screen share: the data its picture may take, its size and its frame rate. Each choice is
 * handed to [onChange] at once, so it shows on a running share while the dialog is open.
 */
@Composable
fun ViewerLimitDialog(name: String, limit: ViewerLimit, onChange: (ViewerLimit) -> Unit, onDismiss: () -> Unit) {
    val colors = yapColors
    YapModal(onDismiss = onDismiss, maxWidth = WIDE_DIALOG_WIDTH, onConfirm = onDismiss) {
        BasicText(stringResource(Res.string.call_limit_title, name), style = yapType.headingMd.copy(color = colors.textStrong))
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            BasicText(
                stringResource(Res.string.call_limit_body),
                style = yapType.bodySm.copy(color = colors.textMuted),
                modifier = Modifier.padding(top = 8.dp),
            )
            val asShared = stringResource(Res.string.call_limit_as_shared)
            LimitSection(stringResource(Res.string.call_limit_data)) {
                YapChipChoice(
                    options = listOf(stringResource(Res.string.call_limit_data_none) to null) + ViewerData.entries.map {
                        stringResource(Res.string.call_limit_data_hour, it.megabytesPerHour) to it
                    },
                    selected = limit.data,
                    onSelect = { onChange(limit.copy(data = it)) },
                )
                BasicText(
                    stringResource(Res.string.call_limit_data_desc),
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            LimitSection(stringResource(Res.string.call_share_resolution)) {
                YapChipChoice(
                    options = listOf(asShared to null) + ViewerSize.entries.map { "${it.size.height}p" to it },
                    selected = limit.size,
                    onSelect = { onChange(limit.copy(size = it)) },
                )
            }
            LimitSection(stringResource(Res.string.call_share_frame_rate)) {
                YapChipChoice(
                    options = listOf(asShared to null) + ViewerFrameRate.entries.map {
                        stringResource(Res.string.call_share_fps, it.fps) to it
                    },
                    selected = limit.frameRate,
                    onSelect = { onChange(limit.copy(frameRate = it)) },
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.End) {
            YapButton(stringResource(Res.string.call_limit_done), onDismiss, icon = FontAwesomeIcons.Solid.Check)
        }
    }
}

@Composable
private fun LimitSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 16.dp)) {
        BasicText(
            title.uppercase(),
            style = yapType.headingXs.copy(color = yapColors.textMuted),
            modifier = Modifier.padding(bottom = 6.dp),
        )
        content()
    }
}
