@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.time.Clock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.state.RoomFixtures.account
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.protocol.AccountId

/** A [FriendsController] over a [FakeFriendService], for an account that knows alice and bob. */
class FriendsFixture(private val scope: TestScope, clock: Clock = Clock.System) {
    val alice = AccountId("alice")
    val bob = AccountId("bob")
    val service = FakeFriendService()
    val toasts = Channel<Pair<String, ToastKind>>(Channel.UNLIMITED)
    val prefs = memoryPrefs(scope.backgroundScope)
    val controller = FriendsController(
        scope.backgroundScope,
        service,
        MutableStateFlow(listOf(account(me, "Me", local = true), account(alice, "Alice"), account(bob, "Bob"))),
        prefs,
        clock,
    ) { text, kind -> toasts.trySend(text to kind) }

    init {
        scope.runCurrent()
    }
}
