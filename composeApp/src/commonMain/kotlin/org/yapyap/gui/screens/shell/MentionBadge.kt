package org.yapyap.gui.screens.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.yapyap.gui.components.YapCountBadge
import org.yapyap.gui.components.YapCountBadgeSize
import org.yapyap.gui.prefs.LocalUiPreferences

/** The unread messages that mention the local account, as a count; nothing for none, or with these badges off. */
@Composable
internal fun MentionBadge(
    count: Int,
    modifier: Modifier = Modifier,
    size: YapCountBadgeSize = YapCountBadgeSize.Small,
    ring: Dp = 0.dp,
) {
    val prefs by LocalUiPreferences.current.prefs.collectAsState()
    if (count > 0 && prefs.notifications.showMentionBadges) YapCountBadge(count, modifier, size, ring)
}
