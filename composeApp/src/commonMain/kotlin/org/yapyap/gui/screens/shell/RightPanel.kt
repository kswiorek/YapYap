package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Copy
import compose.icons.fontawesomeicons.solid.Plus
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.UserCog
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.PanelRow
import org.yapyap.gui.components.PanelRowDensity
import org.yapyap.gui.components.StatusDot
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.copy.AccountText
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.orchestrator.runtime.room.RoomMemberView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.gui.state.isGroupRoom
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_close_panel
import yapyap.composeapp.generated.resources.desc_copy_room
import yapyap.composeapp.generated.resources.member_role_admin
import yapyap.composeapp.generated.resources.member_role_owner
import yapyap.composeapp.generated.resources.member_you_suffix
import yapyap.composeapp.generated.resources.room_add_members
import yapyap.composeapp.generated.resources.refusal_direct_room
import yapyap.composeapp.generated.resources.room_manage_member
import yapyap.composeapp.generated.resources.room_members_title
import yapyap.composeapp.generated.resources.room_offline_count
import yapyap.composeapp.generated.resources.room_online_count
import yapyap.composeapp.generated.resources.room_profile_title
import yapyap.composeapp.generated.resources.room_unknown_user

private val HEADER_ICON_SIZE = 16.dp
private val HEADER_ICON_PADDING = 4.dp

@Composable
fun RightPanel(
    details: RoomDetails,
    accounts: Map<AccountId, AccountView>,
    localId: AccountId?,
    onClose: () -> Unit,
    /** Hoisted: dialogs render at the MainShell window overlay, not in this Row. */
    onAddMembers: () -> Unit,
    onManageMember: (AccountId) -> Unit,
    modifier: Modifier = Modifier,
    onCopyRoomId: () -> Unit = {},
) {
    val colors = yapColors
    val isGroup = isGroupRoom(details.type)
    // Render policy (docs/modules/room events.md §3): ACTIVE rows render; REMOVED rows
    // are retained by the fold as history and never listed.
    val activeMembers = remember(details) {
        details.members.filter { it.status == RoomMemberStatus.ACTIVE }
    }
    val localMembership = remember(details, localId) {
        details.members.firstOrNull { it.accountId == localId }
    }
    val isLocalAdmin = localMembership?.role == RoomMemberRole.OWNER ||
            localMembership?.role == RoomMemberRole.ADMIN
    val localActive = localMembership?.status == RoomMemberStatus.ACTIVE
    // A DM's two members are fixed: nothing to add or manage there, the panel says to create a group room instead.
    val canManage = isGroup && isLocalAdmin && localActive && !LocalReadOnly.current

    // Fixed 264 dp pane, flex column: fixed header, weight(1f) list.
    Column(
        modifier.background(colors.bgApp).fillMaxHeight().width(264.dp).padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            BasicText(
                if (isGroup) stringResource(
                    Res.string.room_members_title,
                    activeMembers.size
                ) else stringResource(Res.string.room_profile_title),
                style = yapType.bodyMdMedium.copy(color = colors.textStrong),
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // Solo rooms can grow: the entry point shows whenever the local user may manage, not just in the list view.
            if (canManage) {
                YapIconButton(
                    FontAwesomeIcons.Solid.Plus,
                    stringResource(Res.string.room_add_members),
                    onAddMembers,
                    size = HEADER_ICON_SIZE,
                    padding = HEADER_ICON_PADDING,
                )
            }
            YapIconButton(
                FontAwesomeIcons.Solid.Copy,
                stringResource(Res.string.desc_copy_room),
                onCopyRoomId,
                size = HEADER_ICON_SIZE,
                padding = HEADER_ICON_PADDING,
            )
            YapIconButton(
                FontAwesomeIcons.Solid.Times,
                stringResource(Res.string.desc_close_panel),
                onClose,
                size = HEADER_ICON_SIZE,
                padding = HEADER_ICON_PADDING,
            )
        }
        Spacer(Modifier.height(8.dp))
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (isGroup) {
                MemberList(
                    details = details,
                    accounts = accounts,
                    localId = localId,
                    canManage = canManage,
                    onManage = onManageMember,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                // Prefer an ACTIVE other member; a removed DM peer falls back
                // to the self profile (just-you state) instead of a stale card.
                val selfMember = details.members.firstOrNull { it.accountId == localId }
                val otherMember = details.members.firstOrNull {
                    it.accountId != localId && it.status == RoomMemberStatus.ACTIVE
                } ?: selfMember ?: details.members.firstOrNull()
                val view = otherMember?.let { accounts[it.accountId] }
                if (view != null) {
                    Column(Modifier.fillMaxSize()) {
                        ProfileBody(view = view, roomRole = otherMember.role, modifier = Modifier.weight(1f))
                        BasicText(
                            stringResource(Res.string.refusal_direct_room),
                            style = yapType.bodyXs.copy(color = colors.textMuted),
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                } else BasicText(
                    stringResource(Res.string.room_unknown_user),
                    style = yapType.bodySm.copy(color = colors.textMuted),
                )
            }
        }
    }
}

@Composable
private fun MemberList(
    details: RoomDetails,
    accounts: Map<AccountId, AccountView>,
    localId: AccountId?,
    canManage: Boolean,
    onManage: (AccountId) -> Unit,
    modifier: Modifier = Modifier,
) {
    // ACTIVE only — REMOVED rows are fold history, never listed.
    val visible = details.members.filter { it.status == RoomMemberStatus.ACTIVE }
    val (online, offline) = visible.partition {
        accounts[it.accountId]?.availability?.label == AvailabilityLabel.ONLINE
    }
    val manageLabel = stringResource(Res.string.room_manage_member)
    val sections = listOf(
        MemberSection("online", Res.string.room_online_count, online),
        MemberSection("offline", Res.string.room_offline_count, offline),
    )
    LazyColumn(modifier.fillMaxSize()) {
        sections.filter { it.members.isNotEmpty() }.forEach { section ->
            item(key = "h-${section.key}") {
                SectionHeader(stringResource(section.title, section.members.size))
            }
            items(section.members, key = { "m:${it.accountId.id}" }) { m ->
                MemberRow(
                    view = accounts[m.accountId],
                    id = m.accountId,
                    role = m.role,
                    isLocal = m.accountId == localId,
                    onClick = if (canManage && m.accountId != localId) {
                        { onManage(m.accountId) }
                    } else null,
                    menuExtra = if (canManage && m.accountId != localId) {
                        listOf(
                            ContextMenuItem(FontAwesomeIcons.Solid.UserCog, manageLabel) { onManage(m.accountId) },
                        )
                    } else {
                        emptyList()
                    },
                )
            }
        }
    }
}

private class MemberSection(val key: String, val title: StringResource, val members: List<RoomMemberView>)

@Composable
fun SectionHeader(text: String) {
    BasicText(
        text,
        style = yapType.headingXs.copy(color = yapColors.textMuted),
        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
    )
}

/** One member: avatar, name, availability and the role chip of [role] (none when null); clickable when [onClick] is set. */
@Composable
fun MemberRow(
    view: AccountView?,
    id: AccountId,
    role: RoomMemberRole?,
    isLocal: Boolean,
    onClick: (() -> Unit)?,
    /** Tints the name, as a space role colours its holders. */
    nameColour: Color? = null,
    /** Drawn beside the name. */
    nameBadge: @Composable () -> Unit = {},
    /** Rows the member's right-click menu ends with, after the account actions. */
    menuExtra: List<ContextMenuItem> = emptyList(),
) {
    val colors = yapColors
    val name = view?.displayName ?: stringResource(Res.string.room_unknown_user)
    // A right-click (a long press on touch) opens the account's menu: its actions, then [menuExtra].
    AccountMenuArea(id, extra = menuExtra) {
        PanelRow(
            onClick,
            leading = {
                Box {
                    YapAvatar(id, name, size = 32.dp)
                    StatusDot(
                        view?.availability?.label?.let { it == AvailabilityLabel.ONLINE },
                        Modifier.align(Alignment.BottomEnd).size(10.dp),
                    )
                }
            },
            density = PanelRowDensity.Compact,
            trailing = { role?.let { RoleChip(it) } },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    if (isLocal) stringResource(Res.string.member_you_suffix, name) else name,
                    style = yapType.bodySmMedium.copy(color = nameColour ?: colors.textDefault),
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                nameBadge()
            }
            view?.let {
                BasicText(
                    AccountText.availability(it.availability.label),
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                )
            }
        }
    }
}

/** Room-membership badge (OWNER/ADMIN only — plain members get no chip). */
@Composable
internal fun RoleChip(role: RoomMemberRole) {
    if (role != RoomMemberRole.OWNER && role != RoomMemberRole.ADMIN) return
    Box(
        Modifier.clip(RoundedCornerShape(4.dp)).background(yapColors.modSubtle)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        BasicText(
            if (role == RoomMemberRole.OWNER) stringResource(Res.string.member_role_owner)
            else stringResource(Res.string.member_role_admin),
            style = yapType.bodyXs.copy(color = yapColors.textMuted),
        )
    }
}

@Composable
fun ProfileBody(
    view: AccountView,
    roomRole: RoomMemberRole?,
    modifier: Modifier = Modifier,
) {
    LazyColumn(modifier.fillMaxSize()) {
        item {
            ProfileHeader(view, ringColor = yapColors.bgApp)
            // Room membership only — the global network role is not shown here.
            ProfileDetails(view, Modifier.padding(top = 8.dp)) { if (roomRole != null) RoleChip(roomRole) }
        }
    }
}
