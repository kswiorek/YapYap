package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Bell
import compose.icons.fontawesomeicons.solid.Home
import compose.icons.fontawesomeicons.solid.Plus
import compose.icons.fontawesomeicons.solid.PlusCircle
import compose.icons.fontawesomeicons.solid.Users
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapLogo
import org.yapyap.gui.components.YapTooltip
import org.yapyap.gui.prefs.SpaceRail
import org.yapyap.gui.state.SpaceListItem
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.SpaceId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_friends
import yapyap.composeapp.generated.resources.desc_home
import yapyap.composeapp.generated.resources.desc_inbox
import yapyap.composeapp.generated.resources.desc_new_space
import yapyap.composeapp.generated.resources.desc_sponsor
import yapyap.composeapp.generated.resources.shell_no_room_title

/** What the rail has open: Home, Friends or one space. */
sealed interface RailDestination {
    data object Home : RailDestination

    data object Friends : RailDestination

    data class Space(val spaceId: SpaceId) : RailDestination
}

/**
 * The 72 dp icon rail: Home, Friends and Inbox on top, the spaces in a scrolling region of their own, then the
 * add-space and sponsor buttons.
 */
@Composable
fun Rail(
    destination: RailDestination,
    spaces: List<SpaceListItem>,
    rail: SpaceRail,
    spaceActions: SpaceRailActions,
    onHome: () -> Unit,
    inboxOpen: Boolean,
    /** Invitations not yet accepted; a badge on the bell while above zero. */
    inboxBadge: Int,
    /** Friend requests the Pending tab has not shown yet; a badge on the Friends entry while above zero. */
    friendsBadge: Int,
    onFriends: () -> Unit,
    onInbox: () -> Unit,
    onNewSpace: () -> Unit,
    onSponsor: () -> Unit,
) {
    Column(
        Modifier.width(72.dp).fillMaxHeight().background(yapColors.bgApp).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        RailItem(
            FontAwesomeIcons.Solid.Home,
            destination == RailDestination.Home,
            onHome,
            stringResource(Res.string.desc_home),
        )
        RailItem(
            FontAwesomeIcons.Solid.Users,
            destination == RailDestination.Friends,
            onFriends,
            stringResource(Res.string.desc_friends),
            friendsBadge,
        )
        RailItem(FontAwesomeIcons.Solid.Bell, inboxOpen, onInbox, stringResource(Res.string.desc_inbox), inboxBadge)
        Box(Modifier.padding(vertical = 8.dp).width(32.dp).height(2.dp).background(yapColors.borderNormal))
        SpaceRailColumn(
            rail = rail,
            spaces = spaces,
            selected = (destination as? RailDestination.Space)?.spaceId,
            actions = spaceActions,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
        if (!LocalReadOnly.current) {
            RailItem(FontAwesomeIcons.Solid.Plus, false, onNewSpace, stringResource(Res.string.desc_new_space))
            RailItem(FontAwesomeIcons.Solid.PlusCircle, false, onSponsor, stringResource(Res.string.desc_sponsor))
        }
    }
}

@Composable
private fun RailItem(icon: ImageVector, selected: Boolean, onClick: () -> Unit, description: String, badge: Int = 0) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    // A 4 dp pill gutter (transparent when unselected, so icons never shift) beside a centred 40 dp circle.
    Row(
        Modifier.fillMaxWidth().height(48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.width(4.dp).height(24.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(if (selected) colors.textStrong else Color.Transparent),
        )
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            YapTooltip(description) {
                // Only the inner circle is clipped, so the badge can hang over its edge.
                Box(
                    Modifier.size(40.dp)
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            role = Role.Button,
                            onClick = onClick
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.matchParentSize().clip(CircleShape)
                            .background(if (selected) colors.brand else if (hovered) colors.modHover else colors.bgRaised),
                    )
                    Icon(icon, description, Modifier.size(20.dp), colors.textStrong)
                    if (badge > 0) {
                        Box(
                            Modifier.align(Alignment.BottomEnd).offset(4.dp, 4.dp)
                                .defaultMinSize(minWidth = 20.dp, minHeight = 20.dp)
                                .clip(CircleShape).background(colors.danger)
                                .border(3.dp, colors.bgApp, CircleShape)
                                .padding(horizontal = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                if (badge > MENTION_CAP) "$MENTION_CAP+" else badge.toString(),
                                style = yapType.bodyXs.copy(color = colors.textStrong),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The empty chat pane: logo, title, and up to a few room [recent] names. */
@Composable
fun NoRoomSelected(recent: List<String>) {
    val colors = yapColors
    Box(
        Modifier.fillMaxSize().background(colors.bgChat).padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            YapLogo(size = 56.dp)
            BasicText(
                stringResource(Res.string.shell_no_room_title),
                style = yapType.headingLg.copy(color = colors.textStrong),
                modifier = Modifier.padding(top = 12.dp),
            )
            recent.forEach {
                BasicText(
                    it,
                    style = yapType.bodySm.copy(color = colors.textMuted),
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}
