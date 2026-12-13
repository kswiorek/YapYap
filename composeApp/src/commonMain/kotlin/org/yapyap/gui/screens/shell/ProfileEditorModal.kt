package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Image
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.components.Avatar
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.SoonChip
import org.yapyap.gui.components.StubField
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapModal
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_cancel
import yapyap.composeapp.generated.resources.common_save
import yapyap.composeapp.generated.resources.profile_avatar_change
import yapyap.composeapp.generated.resources.profile_banner_change
import yapyap.composeapp.generated.resources.profile_banner_label
import yapyap.composeapp.generated.resources.profile_bio
import yapyap.composeapp.generated.resources.profile_bio_placeholder
import yapyap.composeapp.generated.resources.profile_display_name
import yapyap.composeapp.generated.resources.profile_display_name_note
import yapyap.composeapp.generated.resources.profile_editor_title
import yapyap.composeapp.generated.resources.profile_links
import yapyap.composeapp.generated.resources.profile_links_placeholder
import yapyap.composeapp.generated.resources.profile_pronouns
import yapyap.composeapp.generated.resources.profile_pronouns_placeholder

private val EDITOR_MAX_WIDTH = 602.dp
private val EDITOR_MAX_HEIGHT = 640.dp
private val BANNER_HEIGHT = 100.dp
private val AVATAR_SIZE = 80.dp

/**
 * W30: the profile editor. Only the display name is shown (read-only, it comes from the account
 * chain); avatar, banner, bio, pronouns and links are dimmed with `Soon` until profile editing exists.
 */
@Composable
fun ProfileEditorModal(local: AccountView, onDismiss: () -> Unit) {
    val colors = yapColors
    val editable = LocalCapabilities.current.profileEditing
    // A card stops growing at its maximum height; a full screen (Compact) is as tall as the window.
    val compact = LocalWidthClass.current == WidthClass.Compact
    YapModal(
        onDismiss = onDismiss,
        maxWidth = EDITOR_MAX_WIDTH,
        modifier = if (compact) Modifier else Modifier.heightIn(max = EDITOR_MAX_HEIGHT),
    ) {
        BasicText(
            stringResource(Res.string.profile_editor_title),
            style = yapType.headingLg.copy(color = colors.textStrong),
        )
        Column(
            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Box {
                BannerSlot(showSoon = !editable)
                Box(Modifier.padding(start = 16.dp, top = BANNER_HEIGHT - AVATAR_SIZE / 2)) {
                    Avatar(local.accountId, local.displayName, size = AVATAR_SIZE)
                }
            }
            Row(
                Modifier.padding(start = AVATAR_SIZE + 32.dp).height(AVATAR_SIZE / 2 - 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    stringResource(Res.string.profile_avatar_change),
                    style = yapType.bodySmMedium.copy(color = colors.textMuted),
                )
                if (!editable) {
                    Spacer(Modifier.width(8.dp))
                    SoonChip()
                }
            }
            Field(stringResource(Res.string.profile_display_name), soon = false) {
                StubField(stringResource(Res.string.profile_display_name), text = local.displayName)
                BasicText(
                    stringResource(Res.string.profile_display_name_note),
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            Field(stringResource(Res.string.profile_bio), soon = !editable) {
                StubField(stringResource(Res.string.profile_bio_placeholder))
            }
            Field(stringResource(Res.string.profile_pronouns), soon = !editable) {
                StubField(stringResource(Res.string.profile_pronouns_placeholder))
            }
            Field(stringResource(Res.string.profile_links), soon = !editable) {
                StubField(stringResource(Res.string.profile_links_placeholder))
            }
        }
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
                onClick = {},
                enabled = editable,
                icon = FontAwesomeIcons.Solid.Check,
            )
        }
    }
}

@Composable
private fun BannerSlot(showSoon: Boolean) {
    val colors = yapColors
    Box(
        Modifier.fillMaxWidth().height(BANNER_HEIGHT)
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(colors.bgSurfaceHigh),
    ) {
        Row(
            Modifier.align(Alignment.TopEnd).padding(8.dp).alpha(0.8f)
                .clip(RoundedCornerShape(YapRadius.xs))
                .background(colors.modHover)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                FontAwesomeIcons.Solid.Image,
                stringResource(Res.string.profile_banner_label),
                Modifier.size(12.dp),
                colors.iconDefault
            )
            Spacer(Modifier.width(6.dp))
            BasicText(
                stringResource(Res.string.profile_banner_change),
                style = yapType.bodyXsMedium.copy(color = colors.textDefault),
            )
            if (showSoon) {
                Spacer(Modifier.width(6.dp))
                SoonChip()
            }
        }
    }
}

@Composable
private fun Field(label: String, soon: Boolean, content: @Composable () -> Unit) {
    Column {
        Row(Modifier.padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(label, style = yapType.headingXs.copy(color = yapColors.textMuted))
            if (soon) {
                Spacer(Modifier.width(8.dp))
                SoonChip()
            }
        }
        content()
    }
}
