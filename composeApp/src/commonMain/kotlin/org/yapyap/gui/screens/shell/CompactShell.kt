package org.yapyap.gui.screens.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Bars
import compose.icons.fontawesomeicons.solid.Bell
import compose.icons.fontawesomeicons.solid.ChevronDown
import compose.icons.fontawesomeicons.solid.ChevronUp
import compose.icons.fontawesomeicons.solid.Cog
import compose.icons.fontawesomeicons.solid.Comments
import compose.icons.fontawesomeicons.solid.Folder
import compose.icons.fontawesomeicons.solid.FolderOpen
import compose.icons.fontawesomeicons.solid.Home
import compose.icons.fontawesomeicons.solid.LayerGroup
import compose.icons.fontawesomeicons.solid.Pen
import compose.icons.fontawesomeicons.solid.Plus
import compose.icons.fontawesomeicons.solid.PlusCircle
import compose.icons.fontawesomeicons.solid.Search
import compose.icons.fontawesomeicons.solid.UserCircle
import compose.icons.fontawesomeicons.solid.Users
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.StatusDot
import org.yapyap.gui.components.YapActionMenuArea
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapBottomSheet
import org.yapyap.gui.components.YapCountBadge
import org.yapyap.gui.components.YapCountBadgeSize
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapLogo
import org.yapyap.gui.components.YapSpaceIcon
import org.yapyap.gui.components.swallowTaps
import org.yapyap.gui.copy.AccountText
import org.yapyap.gui.prefs.SpaceRail
import org.yapyap.gui.prefs.SpaceRailEntry
import org.yapyap.gui.state.SpaceListItem
import org.yapyap.gui.state.roomKey
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.protocol.SpaceId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.app_name
import yapyap.composeapp.generated.resources.desc_edit_profile
import yapyap.composeapp.generated.resources.desc_find_room
import yapyap.composeapp.generated.resources.desc_friends
import yapyap.composeapp.generated.resources.desc_home
import yapyap.composeapp.generated.resources.desc_inbox
import yapyap.composeapp.generated.resources.desc_new_room
import yapyap.composeapp.generated.resources.desc_new_space
import yapyap.composeapp.generated.resources.desc_open_menu
import yapyap.composeapp.generated.resources.desc_settings
import yapyap.composeapp.generated.resources.desc_sponsor
import yapyap.composeapp.generated.resources.nav_chats
import yapyap.composeapp.generated.resources.nav_you
import yapyap.composeapp.generated.resources.space_role_move_down
import yapyap.composeapp.generated.resources.space_role_move_up

private val TOP_BAR_HEIGHT = 56.dp
private val NAV_BAR_HEIGHT = 64.dp
/** The drawer is at most this wide, and leaves at least [DRAWER_SCRIM_MIN] of scrim beside it. */
private val DRAWER_MAX_WIDTH = 360.dp
private val DRAWER_SCRIM_MIN = 56.dp
private val ROW_HEIGHT = 48.dp

/** The tabs of the Compact shell's bottom navigation bar. */
enum class CompactTab { Chats, Friends, Inbox, You }

/** The 56 dp bar above the Compact shell's root screens: the drawer button, the app's name and the quick switcher. */
@Composable
fun CompactTopBar(onMenu: () -> Unit, onFind: () -> Unit) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth().height(TOP_BAR_HEIGHT).background(colors.bgApp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        YapIconButton(
            FontAwesomeIcons.Solid.Bars,
            stringResource(Res.string.desc_open_menu),
            onMenu,
            size = 20.dp,
            padding = 14.dp,
        )
        BasicText(
            stringResource(Res.string.app_name),
            style = yapType.headingLg.copy(color = colors.textStrong),
            modifier = Modifier.weight(1f).padding(start = 4.dp),
            maxLines = 1,
        )
        YapIconButton(
            FontAwesomeIcons.Solid.Search,
            stringResource(Res.string.desc_find_room),
            onFind,
            size = 20.dp,
            padding = 14.dp,
        )
    }
}

/**
 * The Compact shell's bottom navigation bar, where the desktop has the rail's destinations and the user panel:
 * chats, friends, the inbox, and the local account ([local], null while it loads), whose tab opens the account sheet.
 */
@Composable
fun CompactNavBar(
    local: AccountView?,
    selected: CompactTab,
    /** Friend requests not shown yet, a dot on the Friends tab while above zero. */
    friendsBadge: Int,
    /** Invitations not yet accepted, counted on the Inbox tab while above zero. */
    inboxBadge: Int,
    onSelect: (CompactTab) -> Unit,
) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth().height(NAV_BAR_HEIGHT).background(colors.bgRaised),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompactTab.entries.forEach { tab ->
            val isSelected = tab == selected
            val tint = if (isSelected) colors.textStrong else colors.iconMuted
            Column(
                Modifier.weight(1f).fillMaxHeight()
                    .clickable(role = Role.Tab, onClick = { onSelect(tab) }),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Box(
                    Modifier.size(width = 56.dp, height = 30.dp)
                        .clip(RoundedCornerShape(percent = 50))
                        .background(if (isSelected) colors.modActive else Color.Transparent),
                    contentAlignment = Alignment.Center,
                ) {
                    when (tab) {
                        CompactTab.Chats -> Icon(FontAwesomeIcons.Solid.Comments, null, Modifier.size(20.dp), tint)
                        CompactTab.Friends -> Box {
                            Icon(FontAwesomeIcons.Solid.Users, null, Modifier.size(20.dp), tint)
                            if (friendsBadge > 0) {
                                Box(
                                    Modifier.align(Alignment.TopEnd).size(8.dp).clip(CircleShape).background(colors.danger),
                                )
                            }
                        }
                        CompactTab.Inbox -> Box {
                            Icon(FontAwesomeIcons.Solid.Bell, null, Modifier.size(20.dp), tint)
                            if (inboxBadge > 0) {
                                YapCountBadge(
                                    inboxBadge,
                                    Modifier.align(Alignment.TopEnd).offset(x = 4.dp, y = (-2).dp),
                                    size = YapCountBadgeSize.Small,
                                )
                            }
                        }
                        CompactTab.You -> if (local == null) {
                            Icon(FontAwesomeIcons.Solid.UserCircle, null, Modifier.size(20.dp), tint)
                        } else {
                            Box {
                                YapAvatar(local.accountId, local.displayName, size = 24.dp)
                                StatusDot(
                                    local.availability.label == AvailabilityLabel.ONLINE,
                                    Modifier.align(Alignment.BottomEnd).size(9.dp),
                                )
                            }
                        }
                    }
                }
                BasicText(
                    stringResource(
                        when (tab) {
                            CompactTab.Chats -> Res.string.nav_chats
                            CompactTab.Friends -> Res.string.desc_friends
                            CompactTab.Inbox -> Res.string.desc_inbox
                            CompactTab.You -> Res.string.nav_you
                        },
                    ),
                    style = yapType.bodyXsMedium.copy(color = tint),
                    modifier = Modifier.padding(top = 4.dp),
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * The rail as a drawer from the left edge (the Compact shell, docs/gui/02-layout-and-adaptive.md §2): the same
 * destinations and actions as [Rail], labelled, with the [spaces] in the [rail]'s order and its folders; a long-press
 * sheet moves a space or folder up and down. A pick, a scrim tap, Esc or a back event closes it.
 */
@Composable
fun RailDrawer(
    destination: RailDestination,
    inboxOpen: Boolean,
    /** Invitations not yet accepted, counted beside the inbox. */
    inboxBadge: Int,
    /** Friend requests not shown yet, counted beside Friends. */
    friendsBadge: Int,
    rail: SpaceRail,
    spaces: List<SpaceListItem>,
    spaceActions: SpaceRailActions,
    onHome: () -> Unit,
    onFriends: () -> Unit,
    onInbox: () -> Unit,
    onSpace: (SpaceId) -> Unit,
    onNewRoom: () -> Unit,
    onNewSpace: () -> Unit,
    onSponsor: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = yapColors
    val shown = remember { MutableTransitionState(false).apply { targetState = true } }
    fun pick(action: () -> Unit): () -> Unit = {
        onDismiss()
        action()
    }
    ScrimOverlay(onDismiss = onDismiss) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
            val width = minOf(maxWidth - DRAWER_SCRIM_MIN, DRAWER_MAX_WIDTH)
            AnimatedVisibility(shown, enter = slideInHorizontally { -it }) {
                Column(
                    Modifier.width(width).fillMaxHeight()
                        .background(colors.bgApp)
                        // Swallows clicks: the scrim beneath would take them as a dismissal.
                        .swallowTaps()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth().height(TOP_BAR_HEIGHT).padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        YapLogo(size = 32.dp)
                        Spacer(Modifier.width(12.dp))
                        BasicText(
                            stringResource(Res.string.app_name),
                            style = yapType.headingLg.copy(color = colors.textStrong),
                        )
                    }
                    val home = destination == RailDestination.Home && !inboxOpen
                    val friends = destination == RailDestination.Friends && !inboxOpen
                    DrawerRow(
                        FontAwesomeIcons.Solid.Home,
                        stringResource(Res.string.desc_home),
                        home,
                        onClick = pick(onHome),
                    )
                    DrawerRow(
                        FontAwesomeIcons.Solid.Users,
                        stringResource(Res.string.desc_friends),
                        friends,
                        badge = friendsBadge,
                        onClick = pick(onFriends),
                    )
                    DrawerRow(
                        FontAwesomeIcons.Solid.Bell,
                        stringResource(Res.string.desc_inbox),
                        inboxOpen,
                        badge = inboxBadge,
                        onClick = pick(onInbox),
                    )
                    Box(
                        Modifier.padding(vertical = 8.dp).fillMaxWidth().height(1.dp).background(colors.borderNormal),
                    )
                    val byKey = remember(spaces) { spaces.associateBy { roomKey(it.details.spaceId.roomId) } }
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                        rail.entries.forEach { entry ->
                            when (entry) {
                                is SpaceRailEntry.Space -> byKey[entry.key]?.let { space ->
                                    DrawerSpaceRow(
                                        space = space,
                                        rail = rail,
                                        selected = (destination as? RailDestination.Space)?.spaceId == space.details.spaceId &&
                                            !inboxOpen,
                                        actions = spaceActions,
                                        onClick = pick { onSpace(space.details.spaceId) },
                                    )
                                }

                                is SpaceRailEntry.Folder -> {
                                    val members = entry.spaces.mapNotNull(byKey::get)
                                    if (members.isNotEmpty()) {
                                        val folderSelected =
                                            (destination as? RailDestination.Space)?.spaceId?.let { id ->
                                                roomKey(id.roomId) in entry.spaces
                                            } == true && !inboxOpen
                                        val items = moveUpDownItems(
                                            onMoveUp = if (rail.moveFolderUp(entry.id) != rail) {
                                                { spaceActions.onMoveFolderUp(entry.id) }
                                            } else {
                                                null
                                            },
                                            onMoveDown = if (rail.moveFolderDown(entry.id) != rail) {
                                                { spaceActions.onMoveFolderDown(entry.id) }
                                            } else {
                                                null
                                            },
                                        )
                                        YapActionMenuArea(
                                            items = items,
                                            modifier = Modifier.fillMaxWidth(),
                                            enabled = items.isNotEmpty(),
                                        ) {
                                            DrawerRow(
                                                leading = {
                                                    Icon(
                                                        if (entry.expanded) FontAwesomeIcons.Solid.FolderOpen
                                                        else FontAwesomeIcons.Solid.Folder,
                                                        null,
                                                        Modifier.size(24.dp),
                                                        colors.iconMuted,
                                                    )
                                                },
                                                label = entry.name ?: members.joinToString(", ") { it.details.name },
                                                selected = folderSelected,
                                                onClick = { spaceActions.onToggleFolder(entry.id) },
                                            )
                                        }
                                        if (entry.expanded) {
                                            members.forEach { space ->
                                                DrawerSpaceRow(
                                                    space = space,
                                                    rail = rail,
                                                    selected = (destination as? RailDestination.Space)?.spaceId ==
                                                        space.details.spaceId && !inboxOpen,
                                                    actions = spaceActions,
                                                    indent = 16.dp,
                                                    onClick = pick { onSpace(space.details.spaceId) },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (spaces.isNotEmpty()) {
                        Box(
                            Modifier.padding(vertical = 8.dp).fillMaxWidth().height(1.dp)
                                .background(colors.borderNormal),
                        )
                    }
                    if (!LocalReadOnly.current) {
                        DrawerRow(
                            FontAwesomeIcons.Solid.Plus,
                            stringResource(Res.string.desc_new_room),
                            false,
                            onClick = pick(onNewRoom),
                        )
                        DrawerRow(
                            FontAwesomeIcons.Solid.LayerGroup,
                            stringResource(Res.string.desc_new_space),
                            false,
                            onClick = pick(onNewSpace),
                        )
                        DrawerRow(
                            FontAwesomeIcons.Solid.PlusCircle,
                            stringResource(Res.string.desc_sponsor),
                            false,
                            onClick = pick(onSponsor),
                        )
                    }
                }
            }
        }
    }
}

/** A space in the drawer, with its long-press/right-click sheet for moving it up or down among its siblings. */
@Composable
private fun DrawerSpaceRow(
    space: SpaceListItem,
    rail: SpaceRail,
    selected: Boolean,
    actions: SpaceRailActions,
    onClick: () -> Unit,
    indent: Dp = 0.dp,
) {
    val key = roomKey(space.details.spaceId.roomId)
    val items = moveUpDownItems(
        onMoveUp = if (rail.moveSpaceUp(key) != rail) ({ actions.onMoveSpaceUp(key) }) else null,
        onMoveDown = if (rail.moveSpaceDown(key) != rail) ({ actions.onMoveSpaceDown(key) }) else null,
    )
    YapActionMenuArea(
        items = items,
        modifier = Modifier.fillMaxWidth(),
        enabled = items.isNotEmpty(),
    ) {
        DrawerRow(
            leading = { YapSpaceIcon(space.details, size = 28.dp) },
            label = space.details.name,
            selected = selected,
            indent = indent,
            onClick = onClick,
        )
    }
}

/**
 * The account sheet the Compact shell's You tab opens, in place of the desktop's user panel: the local account
 * ([local], null while it loads) with its presence, then edit profile and settings. A pick closes it first.
 */
@Composable
fun YouSheet(local: AccountView?, onEditProfile: () -> Unit, onSettings: () -> Unit, onDismiss: () -> Unit) {
    val colors = yapColors
    YapBottomSheet(onDismiss) {
        if (local != null) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box {
                    YapAvatar(local.accountId, local.displayName, size = 48.dp)
                    StatusDot(
                        local.availability.label == AvailabilityLabel.ONLINE,
                        Modifier.align(Alignment.BottomEnd).size(14.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    BasicText(
                        local.displayName,
                        style = yapType.headingMd.copy(color = colors.textStrong),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    BasicText(
                        AccountText.availability(local.availability.label),
                        style = yapType.bodySm.copy(color = colors.textMuted),
                        maxLines = 1,
                    )
                }
            }
            Box(Modifier.padding(vertical = 8.dp).fillMaxWidth().height(1.dp).background(colors.borderNormal))
        }
        Column(Modifier.padding(start = 8.dp, end = 8.dp, bottom = 16.dp)) {
            if (local != null && !LocalReadOnly.current) {
                DrawerRow(FontAwesomeIcons.Solid.Pen, stringResource(Res.string.desc_edit_profile), false) {
                    onDismiss()
                    onEditProfile()
                }
            }
            DrawerRow(FontAwesomeIcons.Solid.Cog, stringResource(Res.string.desc_settings), false) {
                onDismiss()
                onSettings()
            }
        }
    }
}

@Composable
private fun DrawerRow(icon: ImageVector, label: String, selected: Boolean, badge: Int = 0, onClick: () -> Unit) {
    val colors = yapColors
    DrawerRow(
        leading = { Icon(icon, null, Modifier.size(20.dp), if (selected) colors.textStrong else colors.iconDefault) },
        label = label,
        selected = selected,
        onClick = onClick,
        badge = badge,
    )
}

@Composable
private fun DrawerRow(
    leading: @Composable () -> Unit,
    label: String,
    selected: Boolean,
    badge: Int = 0,
    indent: Dp = 0.dp,
    onClick: () -> Unit,
) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth().height(ROW_HEIGHT)
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(if (selected) colors.modActive else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 12.dp + indent, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading()
        Spacer(Modifier.width(16.dp))
        BasicText(
            label,
            style = yapType.bodyMdMedium.copy(color = if (selected) colors.textStrong else colors.textDefault),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (badge > 0) YapCountBadge(badge)
    }
}
