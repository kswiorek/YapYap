package org.yapyap.testfixtures

import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.orchestrator.store.MetadataRepository
import org.yapyap.protocol.FileId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.MetadataBounds
import org.yapyap.protocol.envelopes.MetadataEntry

/** In-memory metadata rows with the store's semantics: [replace] swaps a subject's rows whole, hot media filters on the key. */
internal class FakeMetadataRepository : MetadataRepository {
    private val entries = mutableMapOf<MetadataSubject, List<MetadataEntry>>()
    private val media = mutableMapOf<MetadataSubject, List<StoredMediaRef>>()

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
        this.entries[subject] = entries
        this.media[subject] = media
    }

    override suspend fun entriesOf(subject: MetadataSubject): List<MetadataEntry> = entries[subject].orEmpty()

    override suspend fun mediaOf(subject: MetadataSubject): List<StoredMediaRef> = media[subject].orEmpty()

    override suspend fun mediaByFile(fileId: FileId): List<StoredMediaRef> =
        media.values.flatten().filter { it.ref.fileId == fileId }

    override suspend fun hotMedia(): List<StoredMediaRef> =
        media.values.flatten().filter { it.key in MetadataBounds.HOT_MEDIA_KEYS }
}
