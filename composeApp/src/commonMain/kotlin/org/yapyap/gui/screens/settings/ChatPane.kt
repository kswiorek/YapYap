package org.yapyap.gui.screens.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Broom
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.SoonChip
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapChipChoice
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.embeds.LocalEmbedPreviews
import org.yapyap.gui.files.formatBytes
import org.yapyap.gui.media.LocalYapImageLoader
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_char_count
import yapyap.composeapp.generated.resources.settings_char_count_desc
import yapyap.composeapp.generated.resources.settings_chip_days
import yapyap.composeapp.generated.resources.settings_embed_cache_size
import yapyap.composeapp.generated.resources.settings_embed_cache_size_desc
import yapyap.composeapp.generated.resources.settings_embed_clear
import yapyap.composeapp.generated.resources.settings_embed_clear_desc
import yapyap.composeapp.generated.resources.settings_embed_clear_failed
import yapyap.composeapp.generated.resources.settings_embed_cleared
import yapyap.composeapp.generated.resources.settings_embed_gif_pages
import yapyap.composeapp.generated.resources.settings_embed_gif_pages_desc
import yapyap.composeapp.generated.resources.settings_embed_per_message
import yapyap.composeapp.generated.resources.settings_embed_per_message_desc
import yapyap.composeapp.generated.resources.settings_embed_retention
import yapyap.composeapp.generated.resources.settings_embed_retention_desc
import yapyap.composeapp.generated.resources.settings_embeds
import yapyap.composeapp.generated.resources.settings_embeds_desc
import yapyap.composeapp.generated.resources.settings_keep_copy_up_to
import yapyap.composeapp.generated.resources.settings_keep_copy_up_to_desc
import yapyap.composeapp.generated.resources.settings_nav_chat
import yapyap.composeapp.generated.resources.settings_preview_typing
import yapyap.composeapp.generated.resources.settings_preview_typing_desc
import yapyap.composeapp.generated.resources.settings_send_enter
import yapyap.composeapp.generated.resources.settings_send_enter_desc
import yapyap.composeapp.generated.resources.settings_text_images

private const val MEGABYTE = 1024L * 1024
private val CACHE_SIZES_MB = listOf(64L, 256L, 512L, 1024L)
private val RETENTION_DAYS = listOf(7, 30, 90)
private val EMBEDS_PER_MESSAGE = listOf(1, 3, 5, 10)
private val KEEP_COPY_LIMITS_MB = listOf(25L, 100L, 250L, 1024L)

@Composable
fun ChatPane(session: YapSession) {
    val prefs by session.prefsController.prefs.collectAsState()
    PaneTitle(stringResource(Res.string.settings_nav_chat))
    // Touch sends with the composer's button; the soft keyboard's Enter adds a newline.
    if (!touchInput()) {
        SettingsRow(
            stringResource(Res.string.settings_send_enter),
            stringResource(Res.string.settings_send_enter_desc),
        ) {
            YapSwitch(
                checked = prefs.chat.sendWithEnter,
                onCheckedChange = { v ->
                    session.prefsController.update { it.copy(chat = it.chat.copy(sendWithEnter = v)) }
                },
                label = stringResource(Res.string.settings_send_enter),
            )
        }
    }
    SettingsRow(stringResource(Res.string.settings_char_count), stringResource(Res.string.settings_char_count_desc)) {
        YapSwitch(
            checked = prefs.chat.showCharCount,
            onCheckedChange = { v ->
                session.prefsController.update { it.copy(chat = it.chat.copy(showCharCount = v)) }
            },
            label = stringResource(Res.string.settings_char_count),
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_preview_typing),
        stringResource(Res.string.settings_preview_typing_desc),
    ) { SoonChip() }
    Spacer(Modifier.height(16.dp))
    PaneTitle(stringResource(Res.string.settings_text_images))
    TextAndImagesRows(session)
}

@Composable
private fun TextAndImagesRows(session: YapSession) {
    val prefs by session.prefsController.prefs.collectAsState()
    val embeds = prefs.embeds
    val previews = LocalEmbedPreviews.current
    val imageLoader = LocalYapImageLoader.current
    val scope = rememberCoroutineScope()
    val cleared = stringResource(Res.string.settings_embed_cleared)
    val clearFailed = stringResource(Res.string.settings_embed_clear_failed)
    SettingsRow(stringResource(Res.string.settings_embeds), stringResource(Res.string.settings_embeds_desc)) {
        YapSwitch(
            checked = embeds.previewsEnabled,
            onCheckedChange = { v ->
                session.prefsController.update { it.copy(embeds = it.embeds.copy(previewsEnabled = v)) }
            },
            label = stringResource(Res.string.settings_embeds),
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_embed_gif_pages),
        stringResource(Res.string.settings_embed_gif_pages_desc),
    ) {
        YapSwitch(
            checked = embeds.gifPagesAsGifs,
            onCheckedChange = { v ->
                session.prefsController.update { it.copy(embeds = it.embeds.copy(gifPagesAsGifs = v)) }
            },
            label = stringResource(Res.string.settings_embed_gif_pages),
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_embed_cache_size),
        stringResource(Res.string.settings_embed_cache_size_desc),
        stackOnCompact = true,
    ) {
        YapChipChoice(
            options = CACHE_SIZES_MB.map { formatBytes(it * MEGABYTE) to it * MEGABYTE },
            selected = embeds.cacheMaxBytes,
            onSelect = { v -> session.prefsController.update { it.copy(embeds = it.embeds.copy(cacheMaxBytes = v)) } },
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_embed_retention),
        stringResource(Res.string.settings_embed_retention_desc),
        stackOnCompact = true,
    ) {
        YapChipChoice(
            options = RETENTION_DAYS.map { stringResource(Res.string.settings_chip_days, it) to it },
            selected = embeds.cacheRetentionDays,
            onSelect = { v -> session.prefsController.update { it.copy(embeds = it.embeds.copy(cacheRetentionDays = v)) } },
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_embed_per_message),
        stringResource(Res.string.settings_embed_per_message_desc),
        stackOnCompact = true,
    ) {
        YapChipChoice(
            options = EMBEDS_PER_MESSAGE.map { it.toString() to it },
            selected = embeds.maxPerMessage,
            onSelect = { v -> session.prefsController.update { it.copy(embeds = it.embeds.copy(maxPerMessage = v)) } },
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_keep_copy_up_to),
        stringResource(Res.string.settings_keep_copy_up_to_desc),
        stackOnCompact = true,
    ) {
        YapChipChoice(
            options = KEEP_COPY_LIMITS_MB.map { formatBytes(it * MEGABYTE) to it * MEGABYTE },
            selected = prefs.files.keepCopyMaxBytes,
            onSelect = { v -> session.prefsController.update { it.copy(files = it.files.copy(keepCopyMaxBytes = v)) } },
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_embed_clear),
        stringResource(Res.string.settings_embed_clear_desc),
        stackOnCompact = true,
    ) {
        YapButton(
            stringResource(Res.string.settings_embed_clear),
            onClick = {
                scope.launch {
                    runGuarded {
                        previews.clear()
                        imageLoader.diskCache?.clear()
                        imageLoader.memoryCache?.clear()
                    }.onSuccess { session.showToast(cleared) }
                        .onFailure { session.showToast(clearFailed, ToastKind.Error) }
                }
            },
            variant = YapButtonVariant.Secondary,
            compact = true,
            icon = FontAwesomeIcons.Solid.Broom,
        )
    }
}
