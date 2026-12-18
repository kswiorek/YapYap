package org.yapyap.gui.state

import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.friend.FriendRefusal
import org.yapyap.orchestrator.runtime.friend.FriendService
import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.protocol.AccountId

/** A [FriendService] over a settable [relations] that records the actions called and refuses them all with [refusal] when set. */
class FakeFriendService(initial: Relations = Relations.EMPTY) : FriendService {
    override val relations = MutableStateFlow(initial)
    val calls = mutableListOf<Pair<String, AccountId>>()
    var refusal: FriendRefusal? = null
    var failure: Exception? = null

    private fun act(name: String, account: AccountId): Outcome<FriendRefusal> {
        calls += name to account
        failure?.let { throw it }
        return refusal?.let { Outcome.Refused(it) } ?: Outcome.Published
    }

    override suspend fun request(account: AccountId) = act("request", account)
    override suspend fun withdraw(account: AccountId) = act("withdraw", account)
    override suspend fun decline(account: AccountId) = act("decline", account)
    override suspend fun removeFriend(account: AccountId) = act("removeFriend", account)
    override suspend fun block(account: AccountId) = act("block", account)
    override suspend fun unblock(account: AccountId) = act("unblock", account)
}
