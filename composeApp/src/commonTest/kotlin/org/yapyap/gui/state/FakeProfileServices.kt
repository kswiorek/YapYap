package org.yapyap.gui.state

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.account.AccountService
import org.yapyap.orchestrator.runtime.account.ProfileUpdate
import org.yapyap.orchestrator.runtime.account.ProfileUpdateRefusal
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.identity.AccountProfile
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.IdentityService
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId

private const val UNUSED = "not used by the profile tests"

/** Serves [profiles] and counts reads per account; [change] announces a changed profile. */
class FakeProfileIdentityService : IdentityService {
    val profiles = mutableMapOf<AccountId, AccountProfile>()
    val reads = mutableMapOf<AccountId, Int>()
    private val changes = MutableSharedFlow<AccountId>(extraBufferCapacity = Int.MAX_VALUE)

    override val accounts: StateFlow<List<AccountView>> = MutableStateFlow(emptyList())
    override val localAccount: StateFlow<AccountView?> = MutableStateFlow(null)
    override val profileChanges: SharedFlow<AccountId> = changes

    fun change(id: AccountId, profile: AccountProfile) {
        profiles[id] = profile
        changes.tryEmit(id)
    }

    override suspend fun account(accountId: AccountId): AccountView? = error(UNUSED)

    override suspend fun profile(accountId: AccountId): AccountProfile? {
        reads[accountId] = (reads[accountId] ?: 0) + 1
        return profiles[accountId]
    }
}

/** Records every [ProfileUpdate] and answers with [result]. */
class RecordingAccountService : AccountService {
    val updates = mutableListOf<ProfileUpdate>()
    var result: Outcome<ProfileUpdateRefusal> = Outcome.Published

    override suspend fun updateProfile(update: ProfileUpdate): Outcome<ProfileUpdateRefusal> {
        updates += update
        return result
    }

    override suspend fun removeOwnDevice(deviceId: PeerId, recoveryKey: String?): Outcome<GlobalEventRefusal> =
        error(UNUSED)

    override suspend fun removeThisDevice(recoveryKey: String?): Outcome<GlobalEventRefusal> = error(UNUSED)
    override suspend fun removeOwnAccount(successor: AccountId?): Outcome<GlobalEventRefusal> = error(UNUSED)
    override suspend fun devicesAddedBy(deviceId: PeerId): List<PeerId> = error(UNUSED)
}
