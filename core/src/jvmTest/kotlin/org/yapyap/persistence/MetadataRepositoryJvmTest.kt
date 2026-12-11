package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.orchestrator.store.DefaultMetadataRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MetadataEntry
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/**
 * SQL contract for the metadata tables (docs/spaces/plan-A.md A3): a replace swaps one subject's rows
 * atomically, media is found by file and by key across subjects, and a pixel size round-trips whole
 * or not at all.
 */
class MetadataRepositoryJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private val alice = MetadataSubject.Account(AccountId("alice"))
    private val bob = MetadataSubject.Account(AccountId("bob"))

    private fun fileId(c: Char) = FileId(c.toString().repeat(64))

    private fun media(
        subject: MetadataSubject,
        key: String,
        file: FileId,
        pixelSize: DagPayload.PixelSize? = null,
        scope: RoomId = RoomId.GLOBAL,
    ) = StoredMediaRef(
        subject = subject,
        scopeRoom = scope,
        key = key,
        ref = MediaRef(fileId = file, mimeType = "image/png", totalBytes = 1_024L, pixelSize = pixelSize),
    )

    @Test
    fun replace_swapsOneSubjectsRows_andLeavesOthersUntouched() = runTest {
        connection = openMemoryDatabase()
        val repo = DefaultMetadataRepository(connection!!.database)
        repo.replace(
            alice,
            RoomId.GLOBAL,
            listOf(MetadataEntry("name", "Alice"), MetadataEntry("bio", "old")),
            listOf(media(alice, "avatar", fileId('a'))),
        )
        repo.replace(bob, RoomId.GLOBAL, listOf(MetadataEntry("name", "Bob")), listOf(media(bob, "bg", fileId('b'))))

        repo.replace(
            alice,
            RoomId.GLOBAL,
            listOf(MetadataEntry("name", "Alice Two")),
            listOf(media(alice, "bg", fileId('c'))),
        )

        assertEquals(listOf(MetadataEntry("name", "Alice Two")), repo.entriesOf(alice))
        assertEquals(listOf("bg"), repo.mediaOf(alice).map { it.key })
        assertEquals(listOf(fileId('c')), repo.mediaOf(alice).map { it.ref.fileId })
        assertEquals(listOf(MetadataEntry("name", "Bob")), repo.entriesOf(bob))
        assertEquals(listOf(media(bob, "bg", fileId('b'))), repo.mediaOf(bob))
    }

    @Test
    fun mediaByFile_findsEverySubjectNamingTheFile() = runTest {
        connection = openMemoryDatabase()
        val repo = DefaultMetadataRepository(connection!!.database)
        val roomId = RoomId(Uuid.random())
        val room = MetadataSubject.Room(roomId)
        val shared = fileId('5')
        repo.replace(alice, RoomId.GLOBAL, emptyList(), listOf(media(alice, "avatar", shared)))
        repo.replace(
            bob,
            RoomId.GLOBAL,
            emptyList(),
            listOf(media(bob, "avatar", shared), media(bob, "bg", fileId('6'))),
        )
        repo.replace(room, roomId, emptyList(), listOf(media(room, "avatar", shared, scope = roomId)))

        val found = repo.mediaByFile(shared)

        assertEquals(setOf(alice, bob, room), found.map { it.subject }.toSet())
        assertEquals(setOf(RoomId.GLOBAL, roomId), found.map { it.scopeRoom }.toSet())
        assertEquals(emptyList(), repo.mediaByFile(fileId('7')))
    }

    @Test
    fun hotMedia_filtersOnTheHotKeys() = runTest {
        connection = openMemoryDatabase()
        val repo = DefaultMetadataRepository(connection!!.database)
        repo.replace(
            alice,
            RoomId.GLOBAL,
            emptyList(),
            listOf(
                media(alice, "avatar", fileId('a')),
                media(alice, "photo", fileId('4')),
            ),
        )
        repo.replace(bob, RoomId.GLOBAL, emptyList(), listOf(media(bob, "bg", fileId('b'))))

        assertEquals(setOf("avatar", "bg"), repo.hotMedia().map { it.key }.toSet())
    }

    @Test
    fun pixelSize_roundTrips_whenPresentAndWhenAbsent() = runTest {
        connection = openMemoryDatabase()
        val repo = DefaultMetadataRepository(connection!!.database)
        val sized = DagPayload.PixelSize(width = 640, height = 480)
        repo.replace(
            alice,
            RoomId.GLOBAL,
            emptyList(),
            listOf(media(alice, "avatar", fileId('a'), pixelSize = sized), media(alice, "bg", fileId('b'))),
        )

        val byKey = repo.mediaOf(alice).associateBy { it.key }

        assertEquals(sized, byKey.getValue("avatar").ref.pixelSize)
        assertNull(byKey.getValue("bg").ref.pixelSize)
    }

    @Test
    fun replace_rejectsNullEntryValue() = runTest {
        connection = openMemoryDatabase()
        val repo = DefaultMetadataRepository(connection!!.database)

        assertFails {
            repo.replace(alice, RoomId.GLOBAL, listOf(MetadataEntry("bio", null)), emptyList())
        }
        assertEquals(emptyList(), repo.entriesOf(alice))
    }
}
