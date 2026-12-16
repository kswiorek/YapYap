package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.space_handover_in_progress

/** Shown while a space handover has not reached another account yet: the device must stay online until it has. */
@Composable
fun HandoverBanner() {
    val colors = yapColors
    BasicText(
        stringResource(Res.string.space_handover_in_progress),
        style = yapType.bodySm.copy(color = colors.warning),
        modifier = Modifier.fillMaxWidth().background(colors.bgSurfaceHigh)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    )
}
