package org.yapyap.gui.files

import org.yapyap.gui.media.MediaKind
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.file.FileState

/** What a file card says besides the name and size. */
sealed interface CardStatus {
    data object None : CardStatus
    data class Receiving(val receivedBytes: Long, val totalBytes: Long, val stalled: Boolean) : CardStatus
    data object Requesting : CardStatus
    data object Unavailable : CardStatus
    data object NoSpace : CardStatus
    data object Failed : CardStatus
}

enum class CardAction { Open, SaveCopy, Download, Cancel }

/** What an attachment shows for its [FileState] (docs/modules/gui/11-files-and-embeds.md §3.2). */
sealed interface AttachmentPresentation {
    /** Drawn inline as [kind] (an image, a GIF or a video), never [MediaKind.Other]. */
    data class Media(val source: FileSource, val kind: MediaKind) : AttachmentPresentation

    /** [source] is set when the file is on this device, for [CardAction.Open] and [CardAction.SaveCopy]. */
    data class Card(
        val status: CardStatus,
        val actions: List<CardAction>,
        val source: FileSource? = null,
    ) : AttachmentPresentation
}

/** [state] is null until the file's first read lands: a plain card meanwhile. */
fun attachmentPresentation(state: FileState?, kind: MediaKind): AttachmentPresentation = when (state) {
    null -> AttachmentPresentation.Card(CardStatus.None, emptyList())
    is FileState.Available -> when (kind) {
        MediaKind.Image, MediaKind.Animated, MediaKind.Video -> AttachmentPresentation.Media(state.source, kind)
        MediaKind.Other -> AttachmentPresentation.Card(
            CardStatus.None,
            listOf(CardAction.Open, CardAction.SaveCopy),
            state.source,
        )
    }

    is FileState.Receiving -> AttachmentPresentation.Card(
        CardStatus.Receiving(state.receivedBytes, state.totalBytes, state.stalled),
        listOf(CardAction.Cancel),
    )

    is FileState.Requesting -> AttachmentPresentation.Card(
        if (state.unavailable) CardStatus.Unavailable else CardStatus.Requesting,
        listOf(CardAction.Cancel),
    )

    FileState.NotDownloaded -> AttachmentPresentation.Card(CardStatus.None, listOf(CardAction.Download))
    FileState.NoSpace -> AttachmentPresentation.Card(CardStatus.NoSpace, listOf(CardAction.Download))
    FileState.Failed -> AttachmentPresentation.Card(CardStatus.Failed, listOf(CardAction.Download))
}
