package org.yapyap.gui.files

import org.yapyap.gui.media.MediaKind
import org.yapyap.gui.media.mediaKind
import org.yapyap.orchestrator.file.FileStorage
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.orchestrator.runtime.file.StoredFile
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId

/** The header of the files page: the bytes this device keeps for its files, and how many files it lists. */
data class StorageSummary(val usedBytes: Long, val fileCount: Int)

fun storageSummary(files: List<StoredFile>): StorageSummary =
    StorageSummary(files.sumOf(::bytesOnDisk), files.size)

/**
 * The bytes a file takes on this device: a copy's size, the bytes already received of a file still
 * arriving, and nothing for a reference (the user's original stays where it is).
 */
fun bytesOnDisk(file: StoredFile): Long {
    val state = file.state
    return when {
        state is FileState.Receiving -> state.receivedBytes
        file.storage == FileStorage.COPY -> file.totalBytes
        else -> 0L
    }
}

/** The room chip: every room, the files whose send has not reached a message yet, or one room. */
sealed interface RoomFilter {
    data object All : RoomFilter
    data object NotSentYet : RoomFilter
    data class Room(val roomId: RoomId) : RoomFilter
}

enum class KindFilter { All, Images, Other }

enum class DirectionFilter { All, SentByMe, Received }

data class StoredFilesFilter(
    val room: RoomFilter = RoomFilter.All,
    val kind: KindFilter = KindFilter.All,
    val direction: DirectionFilter = DirectionFilter.All,
)

/** Keeps the files that match every chip of [filter]; [localAccountId] tells the sent files from the received. */
fun filterStoredFiles(
    files: List<StoredFile>,
    filter: StoredFilesFilter,
    localAccountId: AccountId?,
): List<StoredFile> = files.filter { file ->
    roomMatches(file, filter.room) && kindMatches(file, filter.kind) && directionMatches(
        file,
        filter.direction,
        localAccountId
    )
}

private fun roomMatches(file: StoredFile, room: RoomFilter): Boolean = when (room) {
    RoomFilter.All -> true
    RoomFilter.NotSentYet -> file.origin == null
    is RoomFilter.Room -> file.origin?.roomId == room.roomId
}

private fun kindMatches(file: StoredFile, kind: KindFilter): Boolean = when (kind) {
    KindFilter.All -> true
    KindFilter.Images -> mediaKind(file.mimeType) == MediaKind.Image
    KindFilter.Other -> mediaKind(file.mimeType) == MediaKind.Other
}

private fun directionMatches(file: StoredFile, direction: DirectionFilter, localAccountId: AccountId?): Boolean {
    val sender = file.origin?.senderAccountId
    return when (direction) {
        DirectionFilter.All -> true
        DirectionFilter.SentByMe -> sender != null && sender == localAccountId
        DirectionFilter.Received -> sender != null && sender != localAccountId
    }
}
