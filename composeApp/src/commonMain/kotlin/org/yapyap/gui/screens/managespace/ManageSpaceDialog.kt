package org.yapyap.gui.screens.managespace

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Undo
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ConfirmDialog
import org.yapyap.gui.components.NavPane
import org.yapyap.gui.components.NavPanel
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapSpaceIcon
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.media.ProfileImageKind
import org.yapyap.gui.screens.shell.ImageActions
import org.yapyap.gui.screens.shell.PROFILE_ICON_RING
import org.yapyap.gui.screens.shell.ProfileBanner
import org.yapyap.gui.screens.shell.SPACE_ICON_CORNER
import org.yapyap.gui.screens.shell.clickableIf
import org.yapyap.gui.screens.shell.shownImage
import org.yapyap.gui.screens.shell.spaceBannerBrush
import org.yapyap.gui.state.MemberAction
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.SpaceDraft
import org.yapyap.gui.state.rememberImageSource
import org.yapyap.gui.state.roomKey
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceMediaKeys
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomMemberRole
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_reset
import yapyap.composeapp.generated.resources.common_save
import yapyap.composeapp.generated.resources.desc_close
import yapyap.composeapp.generated.resources.manage_space_archive
import yapyap.composeapp.generated.resources.manage_space_archive_body
import yapyap.composeapp.generated.resources.manage_space_archive_desc
import yapyap.composeapp.generated.resources.manage_space_archive_title
import yapyap.composeapp.generated.resources.manage_space_banner_remove
import yapyap.composeapp.generated.resources.manage_space_description_hint
import yapyap.composeapp.generated.resources.manage_space_discard_body
import yapyap.composeapp.generated.resources.manage_space_discard_confirm
import yapyap.composeapp.generated.resources.manage_space_discard_title
import yapyap.composeapp.generated.resources.manage_space_icon_remove
import yapyap.composeapp.generated.resources.manage_space_join_open
import yapyap.composeapp.generated.resources.manage_space_join_open_desc
import yapyap.composeapp.generated.resources.manage_space_members
import yapyap.composeapp.generated.resources.manage_space_name_hint
import yapyap.composeapp.generated.resources.manage_space_overview
import yapyap.composeapp.generated.resources.manage_space_title
import yapyap.composeapp.generated.resources.manage_space_unarchive
import yapyap.composeapp.generated.resources.manage_space_unarchive_body
import yapyap.composeapp.generated.resources.manage_space_unarchive_desc
import yapyap.composeapp.generated.resources.manage_space_unarchive_title
import yapyap.composeapp.generated.resources.manage_space_unsaved
import yapyap.composeapp.generated.resources.room_unknown_user
import yapyap.composeapp.generated.resources.space_member_ban
import yapyap.composeapp.generated.resources.space_member_ban_body
import yapyap.composeapp.generated.resources.space_member_ban_title
import yapyap.composeapp.generated.resources.space_member_kick
import yapyap.composeapp.generated.resources.space_member_kick_body
import yapyap.composeapp.generated.resources.space_member_kick_title
import yapyap.composeapp.generated.resources.space_role_delete
import yapyap.composeapp.generated.resources.space_role_delete_confirm
import yapyap.composeapp.generated.resources.space_role_delete_title

private val DESCRIPTION_HEIGHT = 96.dp

/**
 * Manages a space on a local draft of [details] (its [rooms] give the permission rows their names), in the layout of the settings window: a nav of the overview, the
 * roles ([ManageSpaceNav]) and the members beside the pane of the selection (the overview's icon, banner, name,
 * description and join policy, a role's settings, [RolePane], or the members, [MembersPane]). Nothing is written until Save, which hands the draft to [onSave]; the unsaved-changes bar
 * under the panel appears while the draft differs from [details] as the dialog opened, with Reset (back to that
 * baseline) and Save, which is enabled only while the draft is valid. Pictures are chosen through [onChooseImage] and
 * their prepared files handed to [onDiscardImages] when the draft drops them. A save that stops part-way hands back the draft
 * rebased on what it wrote, which replaces the dialog's draft, so the next Save writes only the rest. While [saving] is
 * set the inputs are disabled and Save shows a spinner. Closing with an unsaved draft asks before discarding it.
 *
 * Two kinds of change bypass the draft and act at once, through [onMemberAction] and [onSetArchived], read from the
 * live [details]: membership actions (kick, ban, unban, admin, invitations) and archiving the space. They are
 * not edits that Reset could take back, so they never wait for Save; kick, ban and archiving ask first. [localId]
 * is the local account, never offered actions on itself. An unsaved role assignment of an account that a kick or ban
 * has since removed is refused when saved, with the usual toast.
 */
@Composable
fun ManageSpaceDialog(
    details: SpaceDetails,
    rooms: List<RoomListItem>,
    accountNames: Map<AccountId, String>,
    localId: AccountId?,
    saving: Boolean,
    onDismiss: () -> Unit,
    onMemberAction: (AccountId, MemberAction) -> Unit,
    onSetArchived: (Boolean) -> Unit,
    onSave: (draft: SpaceDraft, onStopped: (SpaceDraft) -> Unit) -> Unit,
    onChooseImage: (ProfileImageKind, onChosen: (PickedFile) -> Unit) -> Unit,
    onDiscardImages: (Collection<ProfileImageChange>) -> Unit,
) {
    var draft by remember(details.spaceId) { mutableStateOf(SpaceDraft.of(details)) }
    var selection by remember(details.spaceId) { mutableStateOf<ManageSelection>(ManageSelection.Overview) }
    var pushed by remember(details.spaceId) { mutableStateOf(false) }
    var confirmingDiscard by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<RoleId?>(null) }
    var confirmingMember by remember { mutableStateOf<Pair<AccountId, MemberAction>?>(null) }
    var confirmingArchive by remember { mutableStateOf(false) }
    val current = selection.resolved(draft)
    val canSave = draft.dirty && draft.valid && !saving
    fun save() {
        if (!canSave) return
        val saved = draft
        onSave(saved) { rebased ->
            selection = selection.rebased(saved, rebased)
            draft = rebased
        }
    }

    fun dismiss() {
        onDiscardImages(draft.media.values)
        onDismiss()
    }

    fun close() {
        if (draft.dirty) confirmingDiscard = true else dismiss()
    }

    fun setImage(key: String, change: ProfileImageChange) {
        draft.media[key]?.let { onDiscardImages(listOf(it)) }
        draft = draft.withMedia(key, change)
    }

    fun chooseImage(key: String, kind: ProfileImageKind) =
        onChooseImage(kind) { file -> setImage(key, ProfileImageChange.Replace(file)) }
    Box(Modifier.fillMaxSize()) {
        ScrimOverlay(onDismiss = if (saving) null else ::close) {
            NavPanel(
                title = stringResource(Res.string.manage_space_title),
                paneTitle = when (current) {
                    ManageSelection.Overview -> stringResource(Res.string.manage_space_overview)
                    ManageSelection.Members -> stringResource(Res.string.manage_space_members)
                    is ManageSelection.Role -> draft.role(current.roleId)?.let { roleDisplayName(it, draft) }.orEmpty()
                },
                pushed = pushed,
                onBack = { pushed = false },
                onClose = ::close,
                closeDescription = stringResource(Res.string.desc_close),
                closeEnabled = !saving,
                nav = { navModifier ->
                    ManageSpaceNav(
                        draft = draft,
                        selected = current,
                        onSelect = {
                            selection = it
                            pushed = true
                        },
                        onDraft = { draft = it },
                        enabled = !saving,
                        modifier = navModifier,
                    )
                },
                pane = { paneModifier ->
                    NavPane(paneModifier) {
                        when (current) {
                            ManageSelection.Overview -> OverviewPane(
                                draft,
                                details,
                                { draft = it },
                                enabled = !saving,
                                onChooseImage = ::chooseImage,
                                onSetImage = ::setImage,
                                onArchive = { confirmingArchive = true },
                            )

                            ManageSelection.Members -> MembersPane(
                                details,
                                localId,
                                accountNames,
                                enabled = !saving,
                                onAction = { target, action ->
                                    if (action.needsConfirmation) confirmingMember = target to action
                                    else onMemberAction(target, action)
                                },
                            )

                            is ManageSelection.Role -> draft.role(current.roleId)?.let { role ->
                                RolePane(role, draft, { draft = it }, rooms, accountNames, !saving) { deleting = it }
                            }
                        }
                    }
                },
                footer = {
                    if (draft.dirty) {
                        UnsavedChangesBar(
                            canSave = canSave,
                            saving = saving,
                            onReset = {
                                onDiscardImages(draft.media.values)
                                draft = draft.reset()
                            },
                            onSave = ::save,
                        )
                    }
                },
            )
        }
        if (confirmingDiscard) {
            ConfirmDialog(
                title = stringResource(Res.string.manage_space_discard_title),
                body = stringResource(Res.string.manage_space_discard_body),
                confirmLabel = stringResource(Res.string.manage_space_discard_confirm),
                onConfirm = ::dismiss,
                onCancel = { confirmingDiscard = false },
            )
        }
        confirmingMember?.let { (target, action) ->
            val name = accountNames[target] ?: stringResource(Res.string.room_unknown_user)
            val banning = action == MemberAction.BAN
            ConfirmDialog(
                title = stringResource(
                    if (banning) Res.string.space_member_ban_title else Res.string.space_member_kick_title,
                    name,
                ),
                body = stringResource(
                    if (banning) Res.string.space_member_ban_body else Res.string.space_member_kick_body,
                    name,
                ),
                confirmLabel = stringResource(if (banning) Res.string.space_member_ban else Res.string.space_member_kick),
                onConfirm = {
                    onMemberAction(target, action)
                    confirmingMember = null
                },
                onCancel = { confirmingMember = null },
            )
        }
        if (confirmingArchive) {
            val archiving = !details.archived
            ConfirmDialog(
                title = stringResource(
                    if (archiving) Res.string.manage_space_archive_title else Res.string.manage_space_unarchive_title,
                ),
                body = stringResource(
                    if (archiving) Res.string.manage_space_archive_body else Res.string.manage_space_unarchive_body,
                ),
                confirmLabel = stringResource(
                    if (archiving) Res.string.manage_space_archive else Res.string.manage_space_unarchive,
                ),
                dangerous = archiving,
                onConfirm = {
                    onSetArchived(archiving)
                    confirmingArchive = false
                },
                onCancel = { confirmingArchive = false },
            )
        }
        deleting?.let { roleId ->
            ConfirmDialog(
                title = stringResource(Res.string.space_role_delete_title),
                body = stringResource(Res.string.space_role_delete_confirm),
                confirmLabel = stringResource(Res.string.space_role_delete),
                onConfirm = {
                    draft = draft.withoutRole(roleId)
                    deleting = null
                },
                onCancel = { deleting = null },
            )
        }
    }
}

/**
 * The space's icon and banner, name, description and join policy (all of the draft), and, for the owner, Archive or
 * Unarchive space ([onArchive] asks first and acts at once) by the live [space].
 */
@Composable
private fun OverviewPane(
    draft: SpaceDraft,
    space: SpaceDetails,
    onDraft: (SpaceDraft) -> Unit,
    enabled: Boolean,
    onChooseImage: (key: String, kind: ProfileImageKind) -> Unit,
    onSetImage: (key: String, change: ProfileImageChange) -> Unit,
    onArchive: () -> Unit,
) {
    PaneTitle(stringResource(Res.string.manage_space_overview))
    val colors = yapColors
    val details = draft.baseline
    val iconChange = draft.media[SpaceMediaKeys.ICON] ?: ProfileImageChange.Keep
    val bannerChange = draft.media[SpaceMediaKeys.BANNER] ?: ProfileImageChange.Keep
    val icon = shownImage(
        iconChange,
        draft.writtenMedia[SpaceMediaKeys.ICON] ?: rememberImageSource(details.media[SpaceMediaKeys.ICON])
    )
    val banner = shownImage(
        bannerChange,
        draft.writtenMedia[SpaceMediaKeys.BANNER] ?: rememberImageSource(details.media[SpaceMediaKeys.BANNER])
    )
    val onIconClick = if (enabled) ({ onChooseImage(SpaceMediaKeys.ICON, ProfileImageKind.Avatar) }) else null
    ProfileBanner(
        bannerBrush = spaceBannerBrush(),
        banner = banner,
        ringColor = colors.bgSurface,
        icon = { size ->
            YapSpaceIcon(
                roomKey(details.spaceId.roomId),
                draft.name.ifBlank { details.name },
                size,
                Modifier.clip(RoundedCornerShape(SPACE_ICON_CORNER)).clickableIf(onIconClick),
                RoundedCornerShape(SPACE_ICON_CORNER),
                icon,
            )
        },
        ringShape = RoundedCornerShape(SPACE_ICON_CORNER + PROFILE_ICON_RING),
        onBannerClick = if (enabled) ({ onChooseImage(SpaceMediaKeys.BANNER, ProfileImageKind.Background) }) else null,
        bannerActions = {
            ImageActions(
                removeLabel = stringResource(Res.string.manage_space_banner_remove),
                change = bannerChange,
                hasImage = banner != null,
                enabled = enabled,
                onSet = { onSetImage(SpaceMediaKeys.BANNER, it) },
                onImage = true,
            )
        },
        iconActions = {
            ImageActions(
                removeLabel = stringResource(Res.string.manage_space_icon_remove),
                change = iconChange,
                hasImage = icon != null,
                enabled = enabled,
                onSet = { onSetImage(SpaceMediaKeys.ICON, it) },
                onImage = false,
            )
        },
    )
    Spacer(Modifier.height(8.dp))
    YapTextField(
        draft.name,
        { onDraft(draft.withName(it)) },
        placeholder = stringResource(Res.string.manage_space_name_hint),
        enabled = enabled,
    )
    Spacer(Modifier.height(8.dp))
    YapTextField(
        draft.description,
        { onDraft(draft.withDescription(it)) },
        modifier = Modifier.height(DESCRIPTION_HEIGHT),
        placeholder = stringResource(Res.string.manage_space_description_hint),
        singleLine = false,
        enabled = enabled,
    )
    SettingsRow(
        stringResource(Res.string.manage_space_join_open),
        stringResource(Res.string.manage_space_join_open_desc),
        Modifier.padding(top = 8.dp),
    ) {
        YapSwitch(
            draft.joinPolicy == JoinPolicy.OPEN,
            { open -> onDraft(draft.withJoinPolicy(if (open) JoinPolicy.OPEN else JoinPolicy.CLOSED)) },
            enabled = enabled,
        )
    }
    if (space.localRole == RoomMemberRole.OWNER) {
        SettingsRow(
            stringResource(if (space.archived) Res.string.manage_space_unarchive else Res.string.manage_space_archive),
            stringResource(
                if (space.archived) Res.string.manage_space_unarchive_desc else Res.string.manage_space_archive_desc,
            ),
        ) {
            YapButton(
                stringResource(if (space.archived) Res.string.manage_space_unarchive else Res.string.manage_space_archive),
                onClick = onArchive,
                variant = if (space.archived) YapButtonVariant.Secondary else YapButtonVariant.Danger,
                enabled = enabled,
                compact = true,
            )
        }
    }
}

/** The bar under the panel while there are unsaved changes: the notice, Reset to the baseline and Save. */
@Composable
private fun UnsavedChangesBar(canSave: Boolean, saving: Boolean, onReset: () -> Unit, onSave: () -> Unit) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth().background(colors.bgRaised).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.End,
    ) {
        BasicText(
            stringResource(Res.string.manage_space_unsaved),
            style = yapType.bodyMd.copy(color = colors.textDefault),
            modifier = Modifier.weight(1f),
        )
        YapButton(
            stringResource(Res.string.common_reset),
            onClick = onReset,
            variant = YapButtonVariant.Secondary,
            enabled = !saving,
            icon = FontAwesomeIcons.Solid.Undo,
        )
        Spacer(Modifier.width(8.dp))
        YapButton(
            stringResource(Res.string.common_save),
            onClick = onSave,
            enabled = canSave,
            icon = FontAwesomeIcons.Solid.Check,
            loading = saving,
        )
    }
}
