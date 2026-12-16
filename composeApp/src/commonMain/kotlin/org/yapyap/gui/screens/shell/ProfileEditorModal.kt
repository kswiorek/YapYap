package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.Trash
import compose.icons.fontawesomeicons.solid.Undo
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.InlineError
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.YapAvatarImage
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapDialogCard
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.media.discardPreparedProfileImage
import org.yapyap.gui.media.prepareProfileImage
import org.yapyap.gui.platform.pickImage
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.state.ProfileEditorController
import org.yapyap.gui.state.rememberProfileView
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.orchestrator.runtime.identity.AccountView
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_cancel
import yapyap.composeapp.generated.resources.common_save
import yapyap.composeapp.generated.resources.profile_avatar_remove
import yapyap.composeapp.generated.resources.profile_banner_remove
import yapyap.composeapp.generated.resources.profile_bio
import yapyap.composeapp.generated.resources.profile_bio_placeholder
import yapyap.composeapp.generated.resources.profile_display_name
import yapyap.composeapp.generated.resources.profile_editor_title
import yapyap.composeapp.generated.resources.profile_image_revert
import yapyap.composeapp.generated.resources.profile_links
import yapyap.composeapp.generated.resources.profile_links_placeholder
import yapyap.composeapp.generated.resources.profile_pronouns
import yapyap.composeapp.generated.resources.profile_pronouns_placeholder
import yapyap.composeapp.generated.resources.profile_saved

private val EDITOR_MAX_WIDTH = 602.dp

/**
 * The profile editor: display name, about me, pronouns, links, avatar and banner. Edits stay in a
 * [ProfileEditorController] draft and are published once on Save.
 */
@Composable
fun ProfileEditorModal(session: YapSession, runtime: OrchestratorRuntime, local: AccountView, onDismiss: () -> Unit) {
    val colors = yapColors
    val scope = rememberCoroutineScope()
    val controller = remember(local.accountId) {
        ProfileEditorController(
            scope,
            local,
            runtime.identity,
            runtime.account,
            ::pickImage,
            ::prepareProfileImage,
            ::discardPreparedProfileImage
        )
    }
    DisposableEffect(controller) { onDispose(controller::dispose) }
    LaunchedEffect(controller) { controller.load() }
    val state by controller.state.collectAsState()
    val committed = rememberProfileView(local.accountId)
    val draft = state.draft
    val savedText = stringResource(Res.string.profile_saved)
    ScrimOverlay(onDismiss = onDismiss, maxContentWidth = EDITOR_MAX_WIDTH) {
        YapDialogCard(Modifier.heightIn(max = 640.dp)) {
            BasicText(
                stringResource(Res.string.profile_editor_title),
                style = yapType.headingLg.copy(color = colors.textStrong),
            )
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                val banner = shownImage(draft.background, committed?.background)
                val avatar = shownImage(draft.avatar, committed?.avatar)
                val onAvatarClick = if (state.busy) null else controller::chooseAvatar
                ProfileBanner(
                    bannerBrush = seededBannerBrush(local.accountId.id),
                    banner = banner,
                    ringColor = colors.bgSurface,
                    icon = { size ->
                        YapAvatarImage(
                            local.accountId,
                            draft.displayName.ifBlank { local.displayName },
                            avatar,
                            Modifier.clip(CircleShape).clickableIf(onAvatarClick),
                            size,
                        )
                    },
                    onBannerClick = if (state.busy) null else controller::chooseBackground,
                    bannerActions = {
                        ImageActions(
                            removeLabel = stringResource(Res.string.profile_banner_remove),
                            change = draft.background,
                            hasImage = banner != null,
                            enabled = !state.busy,
                            onSet = controller::setBackground,
                            onImage = true,
                        )
                    },
                    iconActions = {
                        ImageActions(
                            removeLabel = stringResource(Res.string.profile_avatar_remove),
                            change = draft.avatar,
                            hasImage = avatar != null,
                            enabled = !state.busy,
                            onSet = controller::setAvatar,
                            onImage = false,
                        )
                    },
                )
                Field(stringResource(Res.string.profile_display_name)) {
                    YapTextField(draft.displayName, controller::setDisplayName)
                }
                Field(stringResource(Res.string.profile_bio)) {
                    YapTextField(
                        draft.bio,
                        controller::setBio,
                        placeholder = stringResource(Res.string.profile_bio_placeholder),
                        singleLine = false,
                    )
                }
                Field(stringResource(Res.string.profile_pronouns)) {
                    YapTextField(
                        draft.pronouns,
                        controller::setPronouns,
                        placeholder = stringResource(Res.string.profile_pronouns_placeholder),
                    )
                }
                Field(stringResource(Res.string.profile_links)) {
                    YapTextField(
                        draft.links,
                        controller::setLinks,
                        placeholder = stringResource(Res.string.profile_links_placeholder),
                    )
                }
            }
            state.error?.let { InlineError(it, Modifier.padding(top = 12.dp)) }
            Row(
                Modifier.fillMaxWidth().padding(top = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                YapButton(
                    stringResource(Res.string.common_cancel),
                    onDismiss,
                    variant = YapButtonVariant.Secondary,
                    icon = FontAwesomeIcons.Solid.Times,
                )
                YapButton(
                    stringResource(Res.string.common_save),
                    onClick = {
                        controller.save {
                            session.showToast(savedText, ToastKind.Success)
                            onDismiss()
                        }
                    },
                    enabled = state.canSave,
                    icon = FontAwesomeIcons.Solid.Check,
                )
            }
        }
    }
}

/** The image the editor shows for [change]: the new picture, none when removed, or the [committed] one. */
fun shownImage(change: ProfileImageChange, committed: FileSource?): FileSource? = when (change) {
    ProfileImageChange.Keep -> committed
    ProfileImageChange.Remove -> null
    is ProfileImageChange.Replace -> change.file.source
}

/**
 * Remove and undo icons for one image (a click on the image itself changes it); undo shows while the draft
 * differs from what is committed. Drawn [onImage] they sit on a backdrop so they stay visible over any picture.
 */
@Composable
fun ImageActions(
    removeLabel: String,
    change: ProfileImageChange,
    hasImage: Boolean,
    enabled: Boolean,
    onSet: (ProfileImageChange) -> Unit,
    onImage: Boolean,
) {
    val showUndo = change != ProfileImageChange.Keep
    if (!hasImage && !showUndo) return
    val colors = yapColors
    val backdrop = if (onImage) Modifier.clip(RoundedCornerShape(YapRadius.sm))
        .background(colors.bgSurface.copy(alpha = 0.85f)) else Modifier
    Row(backdrop, verticalAlignment = Alignment.CenterVertically) {
        if (hasImage) {
            YapIconButton(
                FontAwesomeIcons.Solid.Trash,
                removeLabel,
                { if (enabled) onSet(ProfileImageChange.Remove) },
                size = 14.dp
            )
        }
        if (showUndo) {
            YapIconButton(
                FontAwesomeIcons.Solid.Undo,
                stringResource(Res.string.profile_image_revert),
                { if (enabled) onSet(ProfileImageChange.Keep) },
                size = 14.dp,
            )
        }
    }
}

@Composable
private fun Field(label: String, content: @Composable () -> Unit) {
    Column {
        BasicText(
            label,
            style = yapType.headingXs.copy(color = yapColors.textMuted),
            modifier = Modifier.padding(bottom = 6.dp)
        )
        content()
    }
}
