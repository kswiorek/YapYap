package org.yapyap.gui.files

import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.FileStorage
import org.yapyap.orchestrator.runtime.file.FileOrigin
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.orchestrator.runtime.file.StoredFile
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlin.uuid.Uuid

class StorageSummaryTest {
    private val me = AccountId("me")
    private val alice = AccountId("alice")
    private val roomA = RoomId(Uuid.random())
    private val roomB = RoomId(Uuid.random())

    private fun file(
        name: String,
        mimeType: String? = null,
        totalBytes: Long = 100,
        storage: FileStorage? = FileStorage.COPY,
        state: FileState = FileState.Available(FileSource.ContentUri("content://$name")),
        origin: FileOrigin? = FileOrigin(MessageId(Uuid.random()), roomA, alice, Instant.fromEpochMilliseconds(0)),
    ) = StoredFile(
        fileId = FileId(name.padEnd(64, '0')),
        fileName = name,
        mimeType = mimeType,
        totalBytes = totalBytes,
        storage = storage,
        createdAt = Instant.fromEpochMilliseconds(0),
        origin = origin,
        state = state,
    )

    private fun sentBy(sender: AccountId, room: RoomId) =
        FileOrigin(MessageId(Uuid.random()), room, sender, Instant.fromEpochMilliseconds(0))

    @Test
    fun storageSummary_copies_sumTheirTotalBytes() {
        val summary = storageSummary(listOf(file("a", totalBytes = 30), file("b", totalBytes = 70)))

        assertEquals(StorageSummary(usedBytes = 100, fileCount = 2), summary)
    }

    @Test
    fun storageSummary_references_areNotCounted() {
        val summary = storageSummary(listOf(file("a", totalBytes = 30, storage = FileStorage.REFERENCE)))

        assertEquals(StorageSummary(usedBytes = 0, fileCount = 1), summary)
    }

    @Test
    fun storageSummary_arrivingFile_countsItsReceivedBytes() {
        val arriving = file(
            "a",
            totalBytes = 1000,
            storage = null,
            state = FileState.Receiving(receivedBytes = 250, totalBytes = 1000, stalled = false),
        )

        assertEquals(StorageSummary(usedBytes = 250, fileCount = 1), storageSummary(listOf(arriving)))
    }

    @Test
    fun filterStoredFiles_defaultFilter_keepsEveryFile() {
        val files = listOf(file("a"), file("b", origin = null))

        assertEquals(files, filterStoredFiles(files, StoredFilesFilter(), me))
    }

    @Test
    fun filterStoredFiles_roomFilter_keepsOnlyThatRoom() {
        val inA = file("a", origin = sentBy(alice, roomA))
        val inB = file("b", origin = sentBy(alice, roomB))

        val kept = filterStoredFiles(listOf(inA, inB), StoredFilesFilter(room = RoomFilter.Room(roomB)), me)

        assertEquals(listOf(inB), kept)
    }

    @Test
    fun filterStoredFiles_notSentYetRoom_keepsOnlyFilesWithoutOrigin() {
        val unsent = file("a", origin = null)
        val sent = file("b")

        val kept = filterStoredFiles(listOf(unsent, sent), StoredFilesFilter(room = RoomFilter.NotSentYet), me)

        assertEquals(listOf(unsent), kept)
    }

    @Test
    fun filterStoredFiles_imagesKind_keepsOnlyInlineImages() {
        val image = file("a", mimeType = "image/png")
        val document = file("b", mimeType = "application/pdf")

        val kept = filterStoredFiles(listOf(image, document), StoredFilesFilter(kind = KindFilter.Images), me)

        assertEquals(listOf(image), kept)
    }

    @Test
    fun filterStoredFiles_imagesKind_keepsGifs() {
        val gif = file("a", mimeType = "image/gif")
        val document = file("b", mimeType = "application/pdf")

        val kept = filterStoredFiles(listOf(gif, document), StoredFilesFilter(kind = KindFilter.Images), me)

        assertEquals(listOf(gif), kept)
    }

    @Test
    fun filterStoredFiles_imagesKind_dropsVideos() {
        val video = file("a", mimeType = "video/mp4")

        val kept = filterStoredFiles(listOf(video), StoredFilesFilter(kind = KindFilter.Images), me)

        assertEquals(emptyList(), kept)
    }

    @Test
    fun filterStoredFiles_otherKind_keepsVideos() {
        val video = file("a", mimeType = "video/webm")

        val kept = filterStoredFiles(listOf(video), StoredFilesFilter(kind = KindFilter.Other), me)

        assertEquals(listOf(video), kept)
    }

    @Test
    fun filterStoredFiles_otherKind_keepsEverythingThatIsNotAnInlineImage() {
        val image = file("a", mimeType = "image/jpeg")
        val document = file("b", mimeType = "application/pdf")
        val unknown = file("c", mimeType = null)

        val kept = filterStoredFiles(listOf(image, document, unknown), StoredFilesFilter(kind = KindFilter.Other), me)

        assertEquals(listOf(document, unknown), kept)
    }

    @Test
    fun filterStoredFiles_sentByMe_keepsOnlyFilesIHaveSent() {
        val mine = file("a", origin = sentBy(me, roomA))
        val received = file("b", origin = sentBy(alice, roomA))

        val kept =
            filterStoredFiles(listOf(mine, received), StoredFilesFilter(direction = DirectionFilter.SentByMe), me)

        assertEquals(listOf(mine), kept)
    }

    @Test
    fun filterStoredFiles_received_keepsOnlyFilesFromOthers() {
        val mine = file("a", origin = sentBy(me, roomA))
        val received = file("b", origin = sentBy(alice, roomA))

        val kept =
            filterStoredFiles(listOf(mine, received), StoredFilesFilter(direction = DirectionFilter.Received), me)

        assertEquals(listOf(received), kept)
    }
}
