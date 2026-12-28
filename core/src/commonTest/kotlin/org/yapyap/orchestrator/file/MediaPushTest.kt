package org.yapyap.orchestrator.file

import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.RecordingOutgoingAttachments
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MediaPushTest {
    private val own = AccountId("own")
    private val peer = AccountId("peer")
    private val other = AccountId("other")
    private val room = RoomId.GLOBAL
    private val avatar = ref('a')
    private val background = ref('b')

    private fun ref(c: Char) = MediaRef(FileId(c.toString().repeat(64)), "image/png", 10L, null)

    private fun push(attachments: RecordingOutgoingAttachments) =
        MediaPush(attachments, FakeRoomRepository(mapOf(room to listOf(own, peer, other))), FakeIdentities(localAccountId = own))

    @Test
    fun pushHot_hotKeysWithRefs_pushedToEveryOtherMember() = runTest {
        val attachments = RecordingOutgoingAttachments()

        push(attachments).pushHot(room, listOf(MediaEntry("avatar", avatar), MediaEntry("bg", background)))

        assertEquals(
            setOf(avatar.fileId to peer, avatar.fileId to other, background.fileId to peer, background.fileId to other),
            attachments.pushes.toSet(),
        )
        assertEquals(4, attachments.pushes.size)
    }

    @Test
    fun pushHot_spaceIconAndBanner_arePushedToEveryOtherMember() = runTest {
        val attachments = RecordingOutgoingAttachments()

        push(attachments).pushHot(room, listOf(MediaEntry("icon", avatar), MediaEntry("banner", background)))

        assertEquals(4, attachments.pushes.size)
    }

    @Test
    fun pushHot_nonHotKeyOrNullRef_isNotPushed() = runTest {
        val attachments = RecordingOutgoingAttachments()

        push(attachments).pushHot(room, listOf(MediaEntry("poster", avatar), MediaEntry("avatar", null)))

        assertTrue(attachments.pushes.isEmpty())
    }

    @Test
    fun pushHot_neverPushesToTheLocalAccount() = runTest {
        val attachments = RecordingOutgoingAttachments()

        push(attachments).pushHot(room, listOf(MediaEntry("avatar", avatar)))

        assertTrue(attachments.pushes.none { it.second == own })
    }
}
