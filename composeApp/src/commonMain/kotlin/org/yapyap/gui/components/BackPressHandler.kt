package org.yapyap.gui.components

import androidx.compose.runtime.Composable
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState

/**
 * Runs [onBack] on a back event while [enabled]: the system back button or gesture on Android and iOS, Esc on the
 * desktop when nothing focused took the key. Of the enabled handlers, the one composed last gets the event, so a
 * dialog's handler wins over the shell's beneath it; with none enabled the platform's own back applies (Android
 * leaves the activity).
 */
@Composable
fun BackPressHandler(enabled: Boolean = true, onBack: () -> Unit) {
    val state = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(state, isBackEnabled = enabled, onBackCompleted = onBack)
}
