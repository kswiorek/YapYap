package org.yapyap.orchestrator.message

import kotlinx.coroutines.test.advanceUntilIdle
import org.yapyap.orchestrator.dag.MessageDraft
import org.yapyap.orchestrator.runtime.message.FanoutReport
import org.yapyap.orchestrator.runtime.message.Message
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.persistence.maskOf
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.envelopes.DagPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** Text sends: the fan-out, and every way a send is refused. */
class DefaultMessagingServiceSendTest {
    private val controlRoomRoles = listOf(RoomMemberRole.OWNER, RoomMemberRole.ADMIN, RoomMemberRole.MEMBER)

    @Test
    fun sendTextMessage_wakesOtherMembersButNotOurOwnDevices() = messagingTest {
        service.sendMessage(roomId, Message("wake up"))

        assertEquals(listOf(remoteAccount), carrier.sent.filter { it.wakePhones }.map { it.target })
    }

    @Test
    fun sendTextMessage_appendsToDag_andFansOutToAllMembers() = messagingTest {
        val result = service.sendMessage(roomId, Message("hello from local"))

        val sent = assertIs<SendMessageResult.Sent>(result)
        // Report counts other members only — the self fan-out (multi-device push) is excluded.
        assertEquals(FanoutReport(membersTotal = 1, membersQueued = 1, membersPullOnly = 0), sent.fanout)
        // Fan-out still reaches all room members — no account-level self-filter (router handles device skip).
        assertEquals(2, sentTargets.size)
        assertTrue(sentTargets.contains(remoteAccount))
        assertTrue(sentTargets.contains(localAccount))

        // DAG contains the message.
        val messages = stored()
        assertEquals(1, messages.size)
        assertEquals("hello from local", (messages[0] as DagPayload.Text).text)
        assertEquals(localAccount, messages[0].senderAccountId)
        // Text-only sends stay synchronous and get no report: the result is the report.
        assertTrue(service.outgoingSends.value.isEmpty())
    }

    @Test
    fun sendTextMessage_parkedFrontier_returnsHistoryIncomplete_andSendsNothing() =
        messagingTest {
            dagEngine.ingest(
                incomingText("waiting for prev", listOf(MessageId(Uuid.random()))),
            )

            val result = service.sendMessage(roomId, Message("hello from local"))

            val refused = assertIs<SendMessageResult.Refused>(result)
            assertEquals(SendRefusal.HistoryIncomplete, refused.reason)
            assertTrue(sentTargets.isEmpty())
            assertEquals(1, stored().size)
        }

    @Test
    fun sendTextMessage_toRoomOfOnlyTheLocalAccount_returnsSuccessWithZeroPeers() = messagingTest {
        val alone = world.addRoom()
        world.join(localAccount, alone)

        val result = service.sendMessage(alone, Message("no peers here"))

        val sent = assertIs<SendMessageResult.Sent>(result)
        assertEquals(FanoutReport(membersTotal = 0, membersQueued = 0, membersPullOnly = 0), sent.fanout)
        assertEquals(listOf(localAccount), sentTargets)
    }

    @Test
    fun sendTextMessage_oversizedText_returnsTooLarge_andDoesNotAppendToDag() =
        messagingTest(maxTextMessageBytes = 8) {
            val result = service.sendMessage(roomId, Message("this text is too long"))

            assertEquals(SendMessageResult.Refused(SendRefusal.TooLarge), result)
            assertTrue(sentTargets.isEmpty())
            assertTrue(stored().isEmpty())
        }

    @Test
    fun sendTextMessage_updatesOpenWindow() = messagingTest {
        val window = service.openRoom(roomId, initialPageSize = 10)
        advanceUntilIdle()
        assertTrue(window.displayItems.value.isEmpty())

        service.sendMessage(roomId, Message("window update"))
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(1, items.size)
        val item = items[0]
        assertEquals("window update", assertIs<MessageDisplayItem.Text>(item).text)
        assertEquals(localAccount, item.accountId)
        window.close()
    }

    @Test
    fun sendMessage_inAThread_landsInTheThreadWindow_andUpdatesTheRootSummary() = messagingTest {
        val root = dagEngine.append(roomId, MessageDraft.Text("root"))
        val main = service.openRoom(roomId)
        val thread = service.openThread(roomId, root.messageId)
        advanceUntilIdle()

        passTime(1L.seconds)
        service.sendMessage(roomId, Message("first reply", threadRoot = root.messageId))
        advanceUntilIdle()

        assertEquals(listOf("first reply"), thread.displayItems.value.map { (it as MessageDisplayItem.Text).text })
        val shownRoot = main.displayItems.value.single() as MessageDisplayItem.Text
        assertEquals(root.messageId, shownRoot.messageId)
        assertEquals(1, shownRoot.thread?.replyCount)
        assertEquals(listOf(root.messageId), service.threads(roomId).map { it.rootId })
        main.close()
        thread.close()
    }

    @Test
    fun sendMessage_threadRootInsideAThread_postsInTheTopThread() = messagingTest {
        val root = dagEngine.append(roomId, MessageDraft.Text("root"))
        val inThread = dagEngine.append(roomId, MessageDraft.Text("reply", threadRoot = root.messageId))

        service.sendMessage(roomId, Message("nested?", threadRoot = inThread.messageId))
        advanceUntilIdle()

        val sent = stored().filterIsInstance<DagPayload.Text>()
            .single { it.text == "nested?" }
        assertEquals(root.messageId, sent.threadRoot)
    }

    @Test
    fun sendMessage_replyTo_isCarriedToTheDisplayItem() = messagingTest {
        val quoted = dagEngine.append(roomId, MessageDraft.Text("quoted"))
        val window = service.openRoom(roomId)
        advanceUntilIdle()

        passTime(1L.seconds)
        service.sendMessage(roomId, Message("answer", replyTo = quoted.messageId))
        advanceUntilIdle()

        val answer = window.displayItems.value.last() as MessageDisplayItem.Text
        assertEquals(quoted.messageId, answer.replyTo)
        window.close()
    }

    @Test
    fun sendMessage_threadNameTooLong_isRefusedTooLarge_andAppendsNothing() = messagingTest {
        val root = dagEngine.append(roomId, MessageDraft.Text("root"))

        val result = service.sendMessage(
            roomId,
            Message("hi", threadRoot = root.messageId, threadName = "x".repeat(service.maxThreadNameChars + 1)),
        )

        assertEquals(SendMessageResult.Refused(SendRefusal.TooLarge), result)
        assertEquals(1, stored().size)
    }

    @Test
    fun sendTextMessage_fanOut_skipsRemovedMembers() = messagingTest {
        world.rooms.removeMember(roomId, remoteAccount)

        val result = service.sendMessage(roomId, Message("hello"))

        val sent = assertIs<SendMessageResult.Sent>(result)
        // The self fan-out (multi-device push) is excluded from the report.
        assertEquals(FanoutReport(membersTotal = 0, membersQueued = 0, membersPullOnly = 0), sent.fanout)
        // REMOVED rows never receive fan-out: only the local account is targeted.
        assertEquals(listOf(localAccount), sentTargets)
    }

    @Test
    fun sendTextMessage_removedLocalAccount_refused() = messagingTest {
        // A removed local account cannot append to the room — refused before any
        // write, so the sender's own messages cannot silently vanish either.
        world.remove(localAccount, at = MessageId(Uuid.random()))

        val result = service.sendMessage(roomId, Message("should not send"))

        val refused = assertIs<SendMessageResult.Refused>(result)
        assertEquals(SendRefusal.NotMember, refused.reason)
        assertTrue(sentTargets.isEmpty())
        assertTrue(stored().isEmpty())
    }

    @Test
    fun sendMessage_localWithoutWrite_isRefusedNotPermitted() = messagingTest {
        world.grant(localAccount, maskOf(AccessBit.READ, AccessBit.REACT))

        val result = service.sendMessage(roomId, Message("muted"))

        assertEquals(SendMessageResult.Refused(SendRefusal.NotPermitted), result)
        assertTrue(stored().isEmpty())
        assertTrue(sentTargets.isEmpty())
    }

    @Test
    fun sendMessage_localBanned_isRefusedNotMember() = messagingTest {
        world.join(localAccount, status = RoomMemberStatus.BANNED, mask = 0)

        val result = service.sendMessage(roomId, Message("banned"))

        assertEquals(SendMessageResult.Refused(SendRefusal.NotMember), result)
        assertTrue(stored().isEmpty())
    }

    @Test
    fun sendMessage_localInvitedOnly_isRefusedNotMember() = messagingTest {
        world.join(localAccount, status = RoomMemberStatus.INVITED, mask = 0)

        val result = service.sendMessage(roomId, Message("not yet"))

        assertEquals(SendMessageResult.Refused(SendRefusal.NotMember), result)
        assertTrue(stored().isEmpty())
    }

    @Test
    fun sendMessage_noLocalRow_isRefusedNotMember() = messagingTest {
        val others = world.addRoom()
        world.join(remoteAccount, others)

        val result = service.sendMessage(others, Message("stranger"))

        assertEquals(SendMessageResult.Refused(SendRefusal.NotMember), result)
        assertTrue(stored(others).isEmpty())
    }

    @Test
    fun sendMessage_controlRoom_isRefusedNotPermittedForEveryRole() = messagingTest {
        for (role in controlRoomRoles) {
            val control = controlRoom(role)

            val result = service.sendMessage(control, Message("no content here"))

            assertEquals(SendMessageResult.Refused(SendRefusal.NotPermitted), result, "role $role")
            assertTrue(stored(control).isEmpty())
        }
    }
}
