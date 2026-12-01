package org.yapyap.gui.files

import kotlinx.io.files.Path
import org.yapyap.gui.media.MediaKind
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.file.FileState
import kotlin.test.Test
import kotlin.test.assertEquals

class AttachmentPresentationTest {
    private val source = FileSource.LocalPath(Path("/tmp/a.png"))

    private fun card(status: CardStatus, vararg actions: CardAction, source: FileSource? = null) =
        AttachmentPresentation.Card(status, actions.toList(), source)

    @Test
    fun attachmentPresentation_unknownState_isPlainCardForEveryKind() {
        MediaKind.entries.forEach {
            assertEquals(card(CardStatus.None), attachmentPresentation(null, it))
        }
    }

    @Test
    fun attachmentPresentation_availableImage_isMediaImage() {
        assertEquals(
            AttachmentPresentation.Media(source, MediaKind.Image),
            attachmentPresentation(FileState.Available(source), MediaKind.Image),
        )
    }

    @Test
    fun attachmentPresentation_availableAnimated_isMediaAnimated() {
        assertEquals(
            AttachmentPresentation.Media(source, MediaKind.Animated),
            attachmentPresentation(FileState.Available(source), MediaKind.Animated),
        )
    }

    @Test
    fun attachmentPresentation_availableVideo_isMediaVideo() {
        assertEquals(
            AttachmentPresentation.Media(source, MediaKind.Video),
            attachmentPresentation(FileState.Available(source), MediaKind.Video),
        )
    }

    @Test
    fun attachmentPresentation_availableOther_offersOpenAndSaveCopy() {
        assertEquals(
            card(CardStatus.None, CardAction.Open, CardAction.SaveCopy, source = source),
            attachmentPresentation(FileState.Available(source), MediaKind.Other),
        )
    }

    @Test
    fun attachmentPresentation_notAvailableStates_lookTheSameForImagesAndOthers() {
        val expected = mapOf(
            FileState.Receiving(5, 10, stalled = false) to card(CardStatus.Receiving(5, 10, false), CardAction.Cancel),
            FileState.Receiving(5, 10, stalled = true) to card(CardStatus.Receiving(5, 10, true), CardAction.Cancel),
            FileState.Requesting(unavailable = false) to card(CardStatus.Requesting, CardAction.Cancel),
            FileState.Requesting(unavailable = true) to card(CardStatus.Unavailable, CardAction.Cancel),
            FileState.NotDownloaded to card(CardStatus.None, CardAction.Download),
            FileState.NoSpace to card(CardStatus.NoSpace, CardAction.Download),
            FileState.Failed to card(CardStatus.Failed, CardAction.Download),
        )
        expected.forEach { (state, presentation) ->
            MediaKind.entries.forEach { kind ->
                assertEquals(presentation, attachmentPresentation(state, kind), "$state / $kind")
            }
        }
    }
}
