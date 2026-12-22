package org.yapyap.orchestrator.runtime.admin

import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.orchestrator.fold.global.NetworkPolicySource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId

/**
 * Admin-gated control plane: thin fail-fast wrappers over the
 * [GlobalEventProjector] publish calls (same pattern as the account service).
 * The fold *ignores* authorization-invalid events silently (stored VERIFIED,
 * no shadow effect), so these pre-checks are the GUI's only refusal feedback —
 * every domain refusal is a value returned BEFORE any write; generic throws
 * are reserved for infrastructure failures. Advisory like every pre-check: a
 * race (e.g. a concurrent demotion) degrades to a no-op publish, never a fork.
 *
 * Stateful in exactly one field: [localIsAdmin] is refreshed off the projector's
 * stateChanges (the chain-derived flag is the read model), hence start/stop —
 * everything else is one-shot suspend calls.
 */
internal class DefaultAdminService(
    private val projector: GlobalEventProjector,
    private val localIdentity: LocalIdentity,
    private val identityReader: IdentityReader,
    private val onboardingState: StateFlow<OnboardingState>,
) : AdminService {

    private val _localIsAdmin = MutableStateFlow(false)
    override val localIsAdmin: StateFlow<Boolean> = _localIsAdmin.asStateFlow()

    private val _networkPolicyUrl = MutableStateFlow("")
    override val networkPolicyUrl: StateFlow<String> = _networkPolicyUrl.asStateFlow()

    private var collectJob: Job? = null

    fun start(scope: CoroutineScope) {
        if (collectJob?.isActive == true) return
        collectJob = scope.launch {
            refreshLocalIsAdmin()
            launch { projector.stateChanges.collect { refreshLocalIsAdmin() } }
            launch {
                projector.networkPolicySource.collect { source ->
                    _networkPolicyUrl.value = (source as? NetworkPolicySource.Url)?.url ?: ""
                }
            }
        }
    }

    fun stop() {
        collectJob?.cancel()
        collectJob = null
    }

    override suspend fun grantAdmin(target: AccountId): Outcome<GlobalEventRefusal> {
        commonRefusal()?.let { return it }
        // Fold mirror (GrantAdmin): the target must exist, be ACTIVE, and be a
        // MEMBER — anything else is a silent no-op the GUI would report as
        // Published. (OWNER implies admin: granting to the owner is a no-op.)
        val status = identityReader.getAccountStatus(target)
            ?: return Outcome.Refused(GlobalEventRefusal.TargetNotFound)
        if (status != IdentityStatus.ACTIVE || identityReader.isAccountAdmin(target)) {
            return Outcome.Refused(GlobalEventRefusal.TargetNotEligible)
        }
        return publish { projector.publishGrantAdmin(target) }
    }

    override suspend fun revokeAdmin(target: AccountId): Outcome<GlobalEventRefusal> {
        commonRefusal()?.let { return it }
        val status = identityReader.getAccountStatus(target)
            ?: return Outcome.Refused(GlobalEventRefusal.TargetNotFound)
        // Owner irrevocable (§3): no forgery — and no admin — can strip the
        // network's repair path. The owner's exit is the self-service handover.
        if (identityReader.isAccountOwner(target)) {
            return Outcome.Refused(GlobalEventRefusal.OwnerIrrevocable)
        }
        // Fold mirror: the target must be ACTIVE and currently ADMIN. Self
        // step-down is legal — the fold honors an admin demoting their own
        // account (the demotion seal is interval-scoped, reversible by re-grant).
        if (status != IdentityStatus.ACTIVE || !identityReader.isAccountAdmin(target)) {
            return Outcome.Refused(GlobalEventRefusal.TargetNotEligible)
        }
        return publish { projector.publishRemoveAdmin(target) }
    }

    override suspend fun removeAccount(target: AccountId): Outcome<GlobalEventRefusal> {
        commonRefusal()?.let { return it }
        // Own account: self-service owns it — it carries the owner-handover
        // gate (the successor field is owner-only; this signature takes none,
        // so an owner self-leave here would be a guaranteed silent no-op).
        if (target == localIdentity.getLocalAccountId()) {
            return Outcome.Refused(GlobalEventRefusal.SelfServiceRequired)
        }
        val status = identityReader.getAccountStatus(target)
            ?: return Outcome.Refused(GlobalEventRefusal.TargetNotFound)
        if (identityReader.isAccountOwner(target)) {
            return Outcome.Refused(GlobalEventRefusal.OwnerIrrevocable)
        }
        if (status != IdentityStatus.ACTIVE) {
            return Outcome.Refused(GlobalEventRefusal.TargetNotEligible)
        }
        return publish { projector.publishRemoveAccount(target) }
    }

    override suspend fun removeDevice(target: PeerId): Outcome<GlobalEventRefusal> {
        commonRefusal()?.let { return it }
        val targetAccount = identityReader.getAccountIdForDevice(target)
            ?: return Outcome.Refused(GlobalEventRefusal.TargetNotFound)
        // Own-account device: self-service owns it — the admin path would
        // bypass the last-device recovery-key gate (self-harm prevention).
        if (targetAccount == localIdentity.getLocalAccountId()) {
            return Outcome.Refused(GlobalEventRefusal.SelfServiceRequired)
        }
        // The owner's devices are unbannable by admins (§3) — the owner removes
        // their own via self-service. A null owner (nothing committed yet) passes.
        if (targetAccount == identityReader.getOwnerAccountId()) {
            return Outcome.Refused(GlobalEventRefusal.OwnerIrrevocable)
        }
        // Provisional target: its AddDevice has not folded here yet, so the
        // removal would be ignored. On an established node this is an invariant
        // assertion — peer rows are committed non-provisional by the fold, never
        // seeded (the only seeding path is the newcomer's own intro handler,
        // mid-onboarding, which [commonRefusal] already refuses).
        if (identityReader.isDeviceProvisional(target)) {
            return Outcome.Refused(GlobalEventRefusal.NotReady)
        }
        // Deliberately NO ACTIVE gate: the fold honors RemoveDevice of an
        // already-BANNED target — the seal mints even when the ban's target is
        // already dead (§3 rule 1) — so refusing would be stricter than the fold.
        return publish { projector.publishRemoveDevice(target) }
    }

    override suspend fun setNetworkPolicyUrl(url: String): Outcome<GlobalEventRefusal> {
        commonRefusal()?.let { return it }
        val trimmed = url.trim()
        // Fold mirror (SetNetworkPolicySource): anything but empty or https is a silent no-op.
        if (trimmed.isNotEmpty() && !trimmed.startsWith("https://") ||
            trimmed.encodeToByteArray().size > GlobalEventPayload.SetNetworkPolicySource.MAX_URL_BYTES
        ) {
            return Outcome.Refused(GlobalEventRefusal.InvalidPolicyUrl)
        }
        return publish { projector.publishSetNetworkPolicySource(trimmed) }
    }

    /** Shared preamble: onboarding in flight → unanchored local device → not admin. */
    private suspend fun commonRefusal(): Outcome<GlobalEventRefusal>? {
        if (onboardingState.value.inProgress) return Outcome.Refused(GlobalEventRefusal.OnboardingActive)
        if (identityReader.isDeviceProvisional(localIdentity.getLocalDeviceId())) {
            return Outcome.Refused(GlobalEventRefusal.NotReady)
        }
        if (!identityReader.isLocalAccountAdmin()) {
            return Outcome.Refused(GlobalEventRefusal.NotAdmin)
        }
        return null
    }

    private suspend fun publish(call: suspend () -> Unit): Outcome<GlobalEventRefusal> {
        return try {
            call()
            Outcome.Published
        } catch (_: DagException) {
            Outcome.Refused(GlobalEventRefusal.NotReady)
        }
    }

    private suspend fun refreshLocalIsAdmin() {
        _localIsAdmin.value = identityReader.isLocalAccountAdmin()
    }
}
