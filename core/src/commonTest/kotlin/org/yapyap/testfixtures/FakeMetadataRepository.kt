package org.yapyap.testfixtures

import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.MetadataSubjectKind
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.orchestrator.store.MetadataRepository
import org.yapyap.protocol.FileId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.MetadataBounds
import org.yapyap.protocol.envelopes.MetadataEntry

/**
 * In-memory metadata rows with the store's semantics: [replace] swaps the rows of one (subject, scope room) whole,
 * hot media filters on the key.
 */
internal class FakeMetadataRepository : MetadataRepository {
    private val entries = mutableMapOf<Pair<MetadataSubject, RoomId>, List<MetadataEntry>>()
    private val media = mutableMapOf<Pair<MetadataSubject, RoomId>, List<StoredMediaRef>>()

    /** How many times [replace] ran, for tests that pin when callers rewrite. */
    var replaceCount = 0
        private set

    override suspend fun replace(
        subject: MetadataSubject,
        scopeRoom: RoomId,
        entries: List<MetadataEntry>,
        media: List<StoredMediaRef>,
    ) {
        replaceCount++
        this.entries[subject to scopeRoom] = entries
        this.media[subject to scopeRoom] = media
    }

    override suspend fun entriesOf(subject: MetadataSubject, scopeRoom: RoomId): List<MetadataEntry> =
        entries[subject to scopeRoom].orEmpty()

    override suspend fun entriesOfKind(
        kind: MetadataSubjectKind,
        scopeRoom: RoomId,
    ): Map<MetadataSubject, List<MetadataEntry>> =
        entries.filter { (key, value) -> key.first.kind == kind && key.second == scopeRoom && value.isNotEmpty() }
            .mapKeys { it.key.first }

    override suspend fun mediaOf(subject: MetadataSubject, scopeRoom: RoomId): List<StoredMediaRef> =
        media[subject to scopeRoom].orEmpty()

    override suspend fun mediaByFile(fileId: FileId): List<StoredMediaRef> =
        media.values.flatten().filter { it.ref.fileId == fileId }

    override suspend fun hotMedia(): List<StoredMediaRef> =
        media.values.flatten().filter { it.key in MetadataBounds.HOT_MEDIA_KEYS }
}
