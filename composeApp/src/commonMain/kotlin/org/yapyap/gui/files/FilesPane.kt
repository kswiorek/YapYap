package org.yapyap.gui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Download
import compose.icons.fontawesomeicons.solid.FileAlt
import compose.icons.fontawesomeicons.solid.FolderOpen
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.TrashAlt
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ConfirmDialog
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.YapChipChoice
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapLinkShape
import org.yapyap.gui.components.yapClickable
import org.yapyap.gui.media.LocalYapImageLoader
import org.yapyap.gui.media.mediaKind
import org.yapyap.gui.screens.settings.SettingsDialog
import org.yapyap.gui.screens.shell.monthRes
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.state.roomTitle
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.FileStorage
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.file.FileOrigin
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.orchestrator.runtime.file.StoredFile
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.attachment_download
import yapyap.composeapp.generated.resources.common_cancel
import yapyap.composeapp.generated.resources.files_action_delete
import yapyap.composeapp.generated.resources.files_action_open
import yapyap.composeapp.generated.resources.files_action_save
import yapyap.composeapp.generated.resources.files_badge_copy
import yapyap.composeapp.generated.resources.files_badge_linked
import yapyap.composeapp.generated.resources.files_count
import yapyap.composeapp.generated.resources.files_date
import yapyap.composeapp.generated.resources.files_delete_frees
import yapyap.composeapp.generated.resources.files_delete_own
import yapyap.composeapp.generated.resources.files_delete_reference
import yapyap.composeapp.generated.resources.files_delete_title
import yapyap.composeapp.generated.resources.files_empty
import yapyap.composeapp.generated.resources.files_filter_all
import yapyap.composeapp.generated.resources.files_filter_all_rooms
import yapyap.composeapp.generated.resources.files_filter_images
import yapyap.composeapp.generated.resources.files_filter_not_sent
import yapyap.composeapp.generated.resources.files_filter_other
import yapyap.composeapp.generated.resources.files_filter_received
import yapyap.composeapp.generated.resources.files_filter_sent_by_me
import yapyap.composeapp.generated.resources.files_no_match
import yapyap.composeapp.generated.resources.files_origin
import yapyap.composeapp.generated.resources.files_origin_own
import yapyap.composeapp.generated.resources.files_read_failed
import yapyap.composeapp.generated.resources.files_state_downloading
import yapyap.composeapp.generated.resources.files_state_failed
import yapyap.composeapp.generated.resources.files_state_no_space
import yapyap.composeapp.generated.resources.files_state_original_missing
import yapyap.composeapp.generated.resources.files_state_requesting
import yapyap.composeapp.generated.resources.files_state_stalled
import yapyap.composeapp.generated.resources.files_state_unavailable
import yapyap.composeapp.generated.resources.files_storage_used
import yapyap.composeapp.generated.resources.files_title
import yapyap.composeapp.generated.resources.files_unknown_room
import yapyap.composeapp.generated.resources.files_unknown_sender
import yapyap.composeapp.generated.resources.room_self_title

/**
 * The Settings section listing what this device stores (docs/modules/gui/11-files-and-embeds.md §5.2).
 * Actions go through [LocalFilesController]; platform file actions that fail become toasts. A file's
 * origin line calls [onOpenMessage] with the message it was sent with (§5.3).
 */
@Composable
fun FilesPane(session: YapSession, runtime: OrchestratorRuntime, onOpenMessage: (RoomId, MessageId) -> Unit) {
    val colors = yapColors
    val scope = rememberCoroutineScope()
    val readFailed = stringResource(Res.string.files_read_failed)
    val controller = remember(runtime) {
        StoredFilesController(scope, runtime.files) { session.showToast(readFailed, ToastKind.Error) }
    }
    DisposableEffect(controller) {
        val job = controller.start()
        onDispose { job.cancel() }
    }
    val stored by controller.stored.collectAsState()
    val local by runtime.identity.localAccount.collectAsState()
    val localId = local?.accountId
    val accounts by runtime.identity.accounts.collectAsState()
    val rooms by runtime.rooms.rooms.collectAsState()
    val filesController = LocalFilesController.current
    val fileActions = rememberFileActions { session.showToast(it, ToastKind.Error) }
    val names = accounts.associate { it.accountId to it.displayName }
    val selfTitle = stringResource(Res.string.room_self_title)
    val roomNames = rooms.associate {
        it.roomId to if (it.type == RoomType.SELF) selfTitle else roomTitle(it, names, localId)
    }
    var filter by remember { mutableStateOf(StoredFilesFilter()) }
    var pendingDelete by remember { mutableStateOf<StoredFile?>(null) }

    val summary = storageSummary(stored)
    val shown = filterStoredFiles(stored, filter, localId)

    PaneTitle(stringResource(Res.string.files_title))
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicText(
            stringResource(Res.string.files_storage_used, formatBytes(summary.usedBytes)),
            style = yapType.bodySmMedium.copy(color = colors.textDefault),
        )
        Spacer(Modifier.width(12.dp))
        BasicText(
            pluralStringResource(Res.plurals.files_count, summary.fileCount, summary.fileCount),
            style = yapType.bodySm.copy(color = colors.textSubtle),
        )
    }

    val unsentFiles = stored.any { it.origin == null }
    val allRooms = stringResource(Res.string.files_filter_all_rooms)
    val notSent = stringResource(Res.string.files_filter_not_sent)
    val unknownRoom = stringResource(Res.string.files_unknown_room)
    val roomOptions = buildList {
        add(allRooms to RoomFilter.All)
        if (unsentFiles) add(notSent to RoomFilter.NotSentYet)
        stored.mapNotNull { it.origin?.roomId }.distinct().forEach { roomId ->
            add((roomNames[roomId]?.takeIf { it.isNotBlank() } ?: unknownRoom) to RoomFilter.Room(roomId))
        }
    }
    val filterRowModifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
    YapChipChoice(roomOptions, filter.room, { filter = filter.copy(room = it) }, filterRowModifier)
    YapChipChoice(
        options = listOf(
            stringResource(Res.string.files_filter_all) to KindFilter.All,
            stringResource(Res.string.files_filter_images) to KindFilter.Images,
            stringResource(Res.string.files_filter_other) to KindFilter.Other,
        ),
        selected = filter.kind,
        onSelect = { filter = filter.copy(kind = it) },
        modifier = filterRowModifier,
    )
    YapChipChoice(
        options = listOf(
            stringResource(Res.string.files_filter_all) to DirectionFilter.All,
            stringResource(Res.string.files_filter_sent_by_me) to DirectionFilter.SentByMe,
            stringResource(Res.string.files_filter_received) to DirectionFilter.Received,
        ),
        selected = filter.direction,
        onSelect = { filter = filter.copy(direction = it) },
        modifier = filterRowModifier,
    )

    when {
        stored.isEmpty() -> BasicText(
            stringResource(Res.string.files_empty),
            style = yapType.bodySm.copy(color = colors.textMuted),
        )

        shown.isEmpty() -> BasicText(
            stringResource(Res.string.files_no_match),
            style = yapType.bodySm.copy(color = colors.textMuted),
        )
    }
    shown.forEach { file ->
        StoredFileRow(
            file = file,
            originLine = originLine(file.origin, localId, names, roomNames),
            onOpenOrigin = file.origin?.let { origin -> { onOpenMessage(origin.roomId, origin.messageId) } },
            onOpen = { source -> fileActions.open(source, file.fileName, file.mimeType) },
            onSave = { source -> fileActions.saveCopy(source, file.fileName, file.mimeType) },
            onDownload = { filesController.download(file.fileId) },
            onCancel = { filesController.cancel(file.fileId) },
            onDelete = { pendingDelete = file },
        )
    }

    pendingDelete?.let { file ->
        SettingsDialog {
            ConfirmDialog(
                title = stringResource(Res.string.files_delete_title),
                body = deleteBody(file, sentByMe = localId != null && file.origin?.senderAccountId == localId),
                confirmLabel = stringResource(Res.string.files_action_delete),
                onConfirm = {
                    pendingDelete = null
                    filesController.delete(file.fileId)
                },
                onCancel = { pendingDelete = null },
            )
        }
    }
}

@Composable
private fun deleteBody(file: StoredFile, sentByMe: Boolean): String = when {
    sentByMe -> stringResource(Res.string.files_delete_own)
    file.storage == FileStorage.REFERENCE -> stringResource(Res.string.files_delete_reference)
    else -> stringResource(Res.string.files_delete_frees, formatBytes(bytesOnDisk(file)))
}

@Composable
private fun originLine(
    origin: FileOrigin?,
    localId: AccountId?,
    names: Map<AccountId, String>,
    roomNames: Map<RoomId, String>,
): String {
    if (origin == null) return stringResource(Res.string.files_filter_not_sent)
    val room = roomNames[origin.roomId]?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.files_unknown_room)
    val sentDate = origin.sentAt.toLocalDateTime(TimeZone.currentSystemDefault()).date
    val date = stringResource(Res.string.files_date, sentDate.day, stringResource(monthRes(sentDate.month)))
    return if (origin.senderAccountId == localId) {
        stringResource(Res.string.files_origin_own, room, date)
    } else {
        val sender = names[origin.senderAccountId] ?: stringResource(Res.string.files_unknown_sender)
        stringResource(Res.string.files_origin, sender, room, date)
    }
}

@Composable
private fun StoredFileRow(
    file: StoredFile,
    originLine: String,
    /** Opens the message the file was sent with; null for a file not sent yet. */
    onOpenOrigin: (() -> Unit)?,
    onOpen: (FileSource) -> Unit,
    onSave: (FileSource) -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = yapColors
    val state = file.state
    val source = (state as? FileState.Available)?.source
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            FileThumbnail(file, source)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                BasicText(
                    file.fileName,
                    style = yapType.bodySmMedium.copy(color = colors.textDefault),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicText(formatBytes(file.totalBytes), style = yapType.bodyXs.copy(color = colors.textMuted))
                    file.storage?.let {
                        Spacer(Modifier.width(8.dp))
                        StorageBadge(it)
                    }
                }
                BasicText(
                    originLine,
                    style = yapType.bodyXs.copy(color = if (onOpenOrigin != null) colors.textLink else colors.textMuted),
                    modifier = if (onOpenOrigin == null) Modifier else {
                        Modifier.yapClickable(YapLinkShape, onClick = onOpenOrigin)
                    },
                )
                stateText(state)?.let {
                    BasicText(it, style = yapType.bodyXs.copy(color = colors.textSubtle))
                }
            }
        }
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (source != null) {
                YapIconButton(
                    icon = FontAwesomeIcons.Solid.FolderOpen,
                    contentDescription = stringResource(Res.string.files_action_open),
                    onClick = { onOpen(source) },
                    size = 16.dp,
                )
                YapIconButton(
                    icon = FontAwesomeIcons.Solid.Download,
                    contentDescription = stringResource(Res.string.files_action_save),
                    onClick = { onSave(source) },
                    size = 16.dp,
                )
            }
            if (state is FileState.NotDownloaded || state is FileState.NoSpace || state is FileState.Failed) {
                YapIconButton(
                    icon = FontAwesomeIcons.Solid.Download,
                    contentDescription = stringResource(Res.string.attachment_download),
                    onClick = onDownload,
                    size = 16.dp,
                )
            }
            if (state is FileState.Receiving || state is FileState.Requesting) {
                YapIconButton(
                    icon = FontAwesomeIcons.Solid.Times,
                    contentDescription = stringResource(Res.string.common_cancel),
                    onClick = onCancel,
                    size = 16.dp,
                )
            }
            YapIconButton(
                icon = FontAwesomeIcons.Solid.TrashAlt,
                contentDescription = stringResource(Res.string.files_action_delete),
                onClick = onDelete,
                size = 16.dp,
                tint = colors.danger,
            )
        }
    }
}

@Composable
private fun FileThumbnail(file: StoredFile, source: FileSource?) {
    val colors = yapColors
    var decodeFailed by remember(file.fileId) { mutableStateOf(false) }
    Box(
        Modifier.size(40.dp).clip(RoundedCornerShape(YapRadius.sm)).background(colors.modSubtle),
        contentAlignment = Alignment.Center,
    ) {
        if (source != null && !decodeFailed && mediaKind(file.mimeType).isImage) {
            AsyncImage(
                model = source,
                contentDescription = file.fileName,
                imageLoader = LocalYapImageLoader.current,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(40.dp),
                onError = { decodeFailed = true },
            )
        } else {
            Icon(FontAwesomeIcons.Solid.FileAlt, null, Modifier.size(20.dp), colors.iconDefault)
        }
    }
}

@Composable
private fun StorageBadge(storage: FileStorage) {
    val label = when (storage) {
        FileStorage.COPY -> stringResource(Res.string.files_badge_copy)
        FileStorage.REFERENCE -> stringResource(Res.string.files_badge_linked)
    }
    Box(
        Modifier.clip(RoundedCornerShape(YapRadius.sm)).background(yapColors.modSubtle).padding(horizontal = 6.dp),
    ) {
        BasicText(label, style = yapType.bodyXsMedium.copy(color = yapColors.textSubtle), maxLines = 1)
    }
}

@Composable
private fun stateText(state: FileState): String? = when (state) {
    is FileState.Available -> null
    is FileState.Receiving -> if (state.stalled) {
        stringResource(Res.string.files_state_stalled)
    } else {
        val percent = if (state.totalBytes > 0) state.receivedBytes * 100 / state.totalBytes else 0L
        stringResource(Res.string.files_state_downloading, percent)
    }

    is FileState.Requesting -> if (state.unavailable) {
        stringResource(Res.string.files_state_unavailable)
    } else {
        stringResource(Res.string.files_state_requesting)
    }

    FileState.NotDownloaded -> stringResource(Res.string.files_state_original_missing)
    FileState.NoSpace -> stringResource(Res.string.files_state_no_space)
    FileState.Failed -> stringResource(Res.string.files_state_failed)
}
