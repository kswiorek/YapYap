package org.yapyap.orchestrator.store

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.MetadataSubjectKind
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.persistence.Media_refs
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.databaseDispatcher
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MetadataBounds
import org.yapyap.protocol.envelopes.MetadataEntry
import kotlin.uuid.Uuid

/** Read view of `metadata_entries` and `media_refs`, for the file layer and the identity service. */
internal interface MetadataReader {
    /** The entries [subject] has under [scopeRoom]: the same subject id under another scope is another set of rows. */
    suspend fun entriesOf(subject: MetadataSubject, scopeRoom: RoomId): List<MetadataEntry>

    /** The entries of every [kind] subject under [scopeRoom], in one read; a subject without entries is absent. */
    suspend fun entriesOfKind(kind: MetadataSubjectKind, scopeRoom: RoomId): Map<MetadataSubject, List<MetadataEntry>>

    suspend fun mediaOf(subject: MetadataSubject, scopeRoom: RoomId): List<StoredMediaRef>

    /** Every subject, and its scope room, that names [fileId] as one of its media. */
    suspend fun mediaByFile(fileId: FileId): List<StoredMediaRef>

    /** The media under [MetadataBounds.HOT_MEDIA_KEYS], across all subjects and scopes; the caller checks entitlement. */
    suspend fun hotMedia(): List<StoredMediaRef>
}

/**
 * Owner of `metadata_entries` and `media_refs` (guide §4). Generated `metadataQueries` stay here.
 */
internal interface MetadataRepository : MetadataReader {
    /**
     * Replaces both row sets of [subject] under [scopeRoom] in one transaction. The entries must be unique by key and carry
     * non-null values; [media] must belong to [subject] and [scopeRoom]. This is account metadata's whole
     * replace. Room diffs merge in the caller first, then call this.
     */
    suspend fun replace(
        subject: MetadataSubject,
        scopeRoom: RoomId,
        entries: List<MetadataEntry>,
        media: List<StoredMediaRef>,
    )
}

internal class DefaultMetadataRepository(
    database: YapYapDatabase,
    private val dbDispatcher: CoroutineDispatcher = databaseDispatcher,
) : MetadataRepository {
    private val queries = database.metadataQueries

    override suspend fun replace(
        subject: MetadataSubject,
        scopeRoom: RoomId,
        entries: List<MetadataEntry>,
        media: List<StoredMediaRef>,
    ): Unit = withContext(dbDispatcher) { replaceNow(subject, scopeRoom, entries, media) }

    /** [replace] on the calling database thread, joining the caller's transaction when there is one. */
    fun replaceNow(
        subject: MetadataSubject,
        scopeRoom: RoomId,
        entries: List<MetadataEntry>,
        media: List<StoredMediaRef>,
    ) {
        require(media.all { it.subject == subject && it.scopeRoom == scopeRoom }) {
            "media must belong to the replaced subject and scope room"
        }
        queries.transaction {
            queries.deleteEntriesOf(subject.kind, subject.idString, scopeRoom)
            queries.deleteMediaOf(subject.kind, subject.idString, scopeRoom)
            entries.forEach { entry ->
                queries.insertEntry(
                    subject_kind = subject.kind,
                    subject_id = subject.idString,
                    scope_room_id = scopeRoom,
                    entry_key = entry.key,
                    entry_value = requireNotNull(entry.value) { "a whole replace stores no null value" },
                )
            }
            media.forEach { stored ->
                queries.insertMedia(
                    subject_kind = subject.kind,
                    subject_id = subject.idString,
                    scope_room_id = scopeRoom,
                    media_key = stored.key,
                    file_id = stored.ref.fileId,
                    mime_type = stored.ref.mimeType,
                    total_bytes = stored.ref.totalBytes,
                    pixel_width = stored.ref.pixelSize?.width?.toLong(),
                    pixel_height = stored.ref.pixelSize?.height?.toLong(),
                )
            }
        }
    }

    override suspend fun entriesOf(subject: MetadataSubject, scopeRoom: RoomId): List<MetadataEntry> =
        withContext(dbDispatcher) {
            queries.selectEntriesOf(subject.kind, subject.idString, scopeRoom).executeAsList()
                .map { MetadataEntry(it.entry_key, it.entry_value) }
        }

    override suspend fun entriesOfKind(
        kind: MetadataSubjectKind,
        scopeRoom: RoomId,
    ): Map<MetadataSubject, List<MetadataEntry>> =
        withContext(dbDispatcher) {
            queries.selectEntriesOfKind(kind, scopeRoom).executeAsList()
                .groupBy({ subjectOf(kind, it.subject_id) }, { MetadataEntry(it.entry_key, it.entry_value) })
        }

    override suspend fun mediaOf(subject: MetadataSubject, scopeRoom: RoomId): List<StoredMediaRef> =
        withContext(dbDispatcher) {
            queries.selectMediaOf(subject.kind, subject.idString, scopeRoom).executeAsList().map { it.toStored() }
        }

    override suspend fun mediaByFile(fileId: FileId): List<StoredMediaRef> = withContext(dbDispatcher) {
        queries.selectMediaByFile(fileId).executeAsList().map { it.toStored() }
    }

    override suspend fun hotMedia(): List<StoredMediaRef> = withContext(dbDispatcher) {
        queries.selectHotMedia(MetadataBounds.HOT_MEDIA_KEYS).executeAsList().map { it.toStored() }
    }

    private fun Media_refs.toStored(): StoredMediaRef = StoredMediaRef(
        subject = subjectOf(subject_kind, subject_id),
        scopeRoom = scope_room_id,
        key = media_key,
        ref = MediaRef(
            fileId = file_id,
            mimeType = mime_type,
            totalBytes = total_bytes,
            pixelSize = pixelSizeOf(pixel_width, pixel_height),
        ),
    )

    /** A corrupt row fails fast: an unknown kind or an id that does not parse is not guessed at. */
    private fun subjectOf(kind: MetadataSubjectKind, id: String): MetadataSubject = when (kind) {
        MetadataSubjectKind.ACCOUNT -> MetadataSubject.Account(AccountId(id))
        MetadataSubjectKind.ROOM -> MetadataSubject.Room(RoomId(Uuid.parseHex(id)))
        MetadataSubjectKind.SPACE -> MetadataSubject.Space(SpaceId(RoomId(Uuid.parseHex(id))))
        MetadataSubjectKind.ROLE -> MetadataSubject.Role(RoleId(Uuid.parseHex(id)))
    }

    /** Both dimensions or neither: a row with one of them is corrupt. */
    private fun pixelSizeOf(width: Long?, height: Long?): DagPayload.PixelSize? = when {
        width == null && height == null -> null
        width != null && height != null -> DagPayload.PixelSize(width.toInt(), height.toInt())
        else -> error("media_refs row has one pixel dimension and not the other")
    }
}
