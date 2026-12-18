package org.yapyap.gui.components

import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.yapyap.gui.platform.touchInput

/**
 * Makes a control's tap target at least 48 dp in both directions on touch; with a pointer the control keeps its
 * visual size. The control's own layout grows to the minimum where its visual is smaller (a switch's inner track
 * stays centred in it); layout still follows the width class otherwise.
 */
@Composable
fun Modifier.yapTouchTarget(): Modifier =
    if (touchInput()) defaultMinSize(minWidth = 48.dp, minHeight = 48.dp) else this
