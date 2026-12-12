package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Cog
import compose.icons.fontawesomeicons.solid.Lock
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.UserPlus
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapDialogCard
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapSpaceIcon
import org.yapyap.gui.state.SpaceListItem
import org.yapyap.gui.state.roomKey
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.RoomMemberStatus
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_close
import yapyap.composeapp.generated.resources.space_archived
import yapyap.composeapp.generated.resources.space_invite
import yapyap.composeapp.generated.resources.space_manage
import yapyap.composeapp.generated.resources.space_overview_archived
import yapyap.composeapp.generated.resources.space_overview_counts
import yapyap.composeapp.generated.resources.space_overview_members
import yapyap.composeapp.generated.resources.space_overview_no_description
import yapyap.composeapp.generated.resources.space_overview_rooms

private const val DESCRIPTION_KEY = "description"
private val PROFILE_MAX_WIDTH = 440.dp
private val BANNER_HEIGHT = 110.dp
private val ICON_SIZE = 80.dp
private val ICON_RING = 6.dp

/** The rail's rounded-square icon, scaled up: its corner keeps the rail's 1:3 ratio to the icon's size. */
private val ICON_CORNER = 26.dp
private val CONTENT_INSET = 16.dp
private const val BANNER_ALPHA = 0.6f

/** The description a space carries as its `description` text entry; blank when it has none. */
fun spaceDescription(space: SpaceListItem): String = space.details.metadata[DESCRIPTION_KEY].orEmpty()

/**
 * [space]'s profile as a modal, like a user's: a banner (a placeholder until space pictures exist), the icon, name,
 * counts and description, then an invite button for whoever may invite and a manage button for the space's admins.
 */
@Composable
fun SpaceProfileModal(space: SpaceListItem, onInvite: () -> Unit, onManage: () -> Unit, onDismiss: () -> Unit) {
    val colors = yapColors
    val members = space.details.members.count { it.status == RoomMemberStatus.ACTIVE }
    val rooms = space.rooms.size
    val description = spaceDescription(space)
    val ringSize = ICON_SIZE + ICON_RING * 2
    ScrimOverlay(onDismiss = onDismiss, maxContentWidth = PROFILE_MAX_WIDTH) {
        YapDialogCard(Modifier.heightIn(max = 640.dp)) {
            Box {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Box(Modifier.fillMaxWidth().height(BANNER_HEIGHT + ringSize / 2)) {
                        Box(
                            Modifier.fillMaxWidth().height(BANNER_HEIGHT).align(Alignment.TopCenter)
                                .clip(RoundedCornerShape(YapRadius.sm))
                                .background(
                                    Brush.linearGradient(
                                        listOf(
                                            colors.brand.copy(alpha = BANNER_ALPHA),
                                            colors.brandActive.copy(alpha = BANNER_ALPHA)
                                        ),
                                    ),
                                ),
                        )
                        Box(
                            Modifier.align(Alignment.BottomStart).padding(start = CONTENT_INSET - ICON_RING)
                                .size(ringSize).clip(RoundedCornerShape(ICON_CORNER + ICON_RING))
                                .background(colors.bgSurface)
                                .padding(ICON_RING),
                        ) {
                            YapSpaceIcon(
                                roomKey(space.details.spaceId.roomId),
                                space.details.name,
                                ICON_SIZE,
                                shape = RoundedCornerShape(ICON_CORNER),
                            )
                        }
                    }
                    Column(Modifier.padding(horizontal = CONTENT_INSET).padding(top = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            BasicText(space.details.name, style = yapType.headingXl.copy(color = colors.textStrong))
                            if (space.details.archived) {
                                Icon(
                                    FontAwesomeIcons.Solid.Lock,
                                    stringResource(Res.string.space_archived),
                                    Modifier.padding(start = 8.dp).size(14.dp),
                                    colors.iconMuted,
                                )
                            }
                        }
                        BasicText(
                            stringResource(
                                Res.string.space_overview_counts,
                                pluralStringResource(Res.plurals.space_overview_members, members, members),
                                pluralStringResource(Res.plurals.space_overview_rooms, rooms, rooms),
                            ),
                            style = yapType.bodySm.copy(color = colors.textMuted),
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        BasicText(
                            description.ifEmpty { stringResource(Res.string.space_overview_no_description) },
                            style = yapType.bodyMd.copy(color = if (description.isEmpty()) colors.textMuted else colors.textDefault),
                            modifier = Modifier.padding(top = 12.dp),
                        )
                        if (space.details.archived) {
                            BasicText(
                                stringResource(Res.string.space_overview_archived),
                                style = yapType.bodySm.copy(color = colors.warning),
                                modifier = Modifier.padding(top = 12.dp),
                            )
                        }
                        Row(Modifier.padding(top = 16.dp, bottom = 4.dp)) {
                            if (space.canInvite) {
                                YapButton(
                                    stringResource(Res.string.space_invite),
                                    onClick = onInvite,
                                    icon = FontAwesomeIcons.Solid.UserPlus,
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            if (space.canCreateRooms && !space.details.archived) {
                                YapButton(
                                    stringResource(Res.string.space_manage),
                                    onClick = onManage,
                                    variant = YapButtonVariant.Secondary,
                                    icon = FontAwesomeIcons.Solid.Cog,
                                )
                            }
                        }
                    }
                }
                YapIconButton(
                    FontAwesomeIcons.Solid.Times,
                    stringResource(Res.string.desc_close),
                    onDismiss,
                    Modifier.align(Alignment.TopEnd).padding(4.dp),
                )
            }
        }
    }
}
