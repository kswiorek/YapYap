package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.At
import compose.icons.fontawesomeicons.solid.Bell
import compose.icons.fontawesomeicons.solid.Clock
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.BackPressHandler
import org.yapyap.gui.components.EmptyState
import org.yapyap.gui.components.SoonChip
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.inbox_mentions_body
import yapyap.composeapp.generated.resources.inbox_mentions_headline
import yapyap.composeapp.generated.resources.inbox_scheduled_body
import yapyap.composeapp.generated.resources.inbox_scheduled_headline
import yapyap.composeapp.generated.resources.inbox_tab_mentions
import yapyap.composeapp.generated.resources.inbox_tab_scheduled
import yapyap.composeapp.generated.resources.inbox_tab_unread
import yapyap.composeapp.generated.resources.inbox_title
import yapyap.composeapp.generated.resources.inbox_unread_body
import yapyap.composeapp.generated.resources.inbox_unread_headline

private val INBOX_WIDTH = 480.dp
private val INBOX_HEIGHT = 600.dp

private enum class InboxTab(
    val label: StringResource,
    val icon: ImageVector,
    val headline: StringResource,
    val body: StringResource,
) {
    Unread(
        Res.string.inbox_tab_unread,
        FontAwesomeIcons.Solid.Bell,
        Res.string.inbox_unread_headline,
        Res.string.inbox_unread_body
    ),
    Mentions(
        Res.string.inbox_tab_mentions,
        FontAwesomeIcons.Solid.At,
        Res.string.inbox_mentions_headline,
        Res.string.inbox_mentions_body
    ),
    Scheduled(
        Res.string.inbox_tab_scheduled,
        FontAwesomeIcons.Solid.Clock,
        Res.string.inbox_scheduled_headline,
        Res.string.inbox_scheduled_body
    ),
}

/**
 * W28: the inbox as a 480 x 600 popout beside the rail bell. A transparent layer behind the card
 * dismisses it on an outside click, Esc or a back event.
 */
@Composable
fun InboxPopout(onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val colors = yapColors
    BackPressHandler(onBack = onDismiss)
    Box(
        modifier.fillMaxSize()
            .clickable(interactionSource = null, indication = null, onClick = onDismiss)
            .onPreviewKeyEvent { event ->
                if (event.key == Key.Escape) {
                    onDismiss()
                    true
                } else false
            },
    ) {
        InboxPage(
            Modifier.align(Alignment.TopStart).padding(start = 80.dp, top = 8.dp, end = 8.dp, bottom = 8.dp)
                .width(INBOX_WIDTH).height(INBOX_HEIGHT)
                .clip(RoundedCornerShape(YapRadius.md))
                .background(colors.bgSurface)
                .border(1.dp, colors.borderNormal, RoundedCornerShape(YapRadius.md))
                .clickable(interactionSource = null, indication = null) { },
        )
    }
}

/** The inbox itself: title, tabs and the selected tab's list; the tabs exist, every one is empty. */
@Composable
fun InboxPage(modifier: Modifier = Modifier) {
    val colors = yapColors
    var tab by remember { mutableStateOf(InboxTab.Unread) }
    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().height(49.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                stringResource(Res.string.inbox_title),
                style = yapType.headingMd.copy(color = colors.textStrong),
            )
            Spacer(Modifier.width(8.dp))
            SoonChip()
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            InboxTab.entries.forEach { InboxTabButton(it, it == tab) { tab = it } }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderNormal))
        EmptyState(tab.icon, stringResource(tab.headline), stringResource(tab.body))
    }
}

@Composable
private fun InboxTabButton(tab: InboxTab, selected: Boolean, onClick: () -> Unit) {
    val colors = yapColors
    Column(
        Modifier.clip(RoundedCornerShape(YapRadius.sm))
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                tab.icon,
                null,
                Modifier.size(12.dp),
                if (selected) colors.textStrong else colors.textMuted,
            )
            Spacer(Modifier.width(6.dp))
            BasicText(
                stringResource(tab.label),
                style = yapType.bodySmMedium.copy(color = if (selected) colors.textStrong else colors.textMuted),
                modifier = Modifier.padding(vertical = 6.dp),
            )
        }
        Box(
            Modifier.height(2.dp).width(24.dp)
                .background(if (selected) colors.brand else Color.Transparent),
        )
    }
}
