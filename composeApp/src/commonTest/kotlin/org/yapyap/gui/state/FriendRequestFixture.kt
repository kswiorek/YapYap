@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.yapyap.gui.prefs.UiPreferences
import org.yapyap.gui.session.NotificationKind
import org.yapyap.gui.state.RoomFixtures.account
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId

/** A [FriendRequestNotifier] over settable relations; nothing is known or seen until a test says so. */
class FriendRequestFixture(private val scope: TestScope) {
    val alice = AccountId("alice")
    val bob = AccountId("bob")
    val dm = RoomId(Uuid.random())
    val relations = MutableStateFlow(Relations.EMPTY)
    val prefs = MutableStateFlow(UiPreferences.DEFAULT)
    val watched = MutableStateFlow(false)
    val sink = RecordingNotificationSink(NotificationKind.FRIEND_REQUEST)
    val sound = RecordingNotificationSound()

    /** Whose DM was looked up: the notifier does so before it reads any text of a notification. */
    val roomsAsked = mutableListOf<AccountId>()

    fun start() {
        FriendRequestNotifier(
            scope = scope.backgroundScope,
            relations = relations,
            accounts = MutableStateFlow(
                listOf(account(me, "Me", local = true), account(alice, "Alice"), account(bob, "Bob")),
            ),
            prefs = prefs,
            watched = watched,
            directRoom = {
                roomsAsked += it
                dm
            },
            sink = sink,
            sound = sound,
        ).start()
        scope.runCurrent()
    }

    /** Requests from each of [from] are now incoming, and the notifier has seen them. */
    fun receive(vararg from: Pair<AccountId, Long>) {
        val incoming = from.toMap().mapValues { Instant.fromEpochMilliseconds(it.value) }
        relations.value = Relations.EMPTY.copy(incoming = incoming)
        scope.runCurrent()
    }
}
