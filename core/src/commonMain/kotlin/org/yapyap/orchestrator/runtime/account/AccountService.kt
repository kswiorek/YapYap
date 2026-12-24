package org.yapyap.orchestrator.runtime.account

import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId

/**
 * Self-service control plane: the local user managing their own devices and
 * account. Needs no admin flag — self-removal is a valid authorization branch
 * on its own. [org.yapyap.orchestrator.runtime.identity.IdentityService] stays
 * read-only; this is where self writes live.
 *
 * Every mutator refuses while newcomer onboarding is in flight (the fold has not
 * anchored the local device yet) and before any write — refusals are values
 * ([Outcome.Refused]); infrastructure failures still throw.
 */
public interface AccountService {
    /**
     * Remove another of the local account's devices (e.g. a lost phone). When the
     * target is the account's last confirmed device, [recoveryKey] must prove
     * possession of the account recovery key (else `RecoveryKeyRequired`) — removing
     * the last device without it bricks the account once the key is lost too.
     */
    public suspend fun removeOwnDevice(deviceId: PeerId, recoveryKey: String? = null): Outcome<GlobalEventRefusal>

    /**
     * Remove this device, keeping the account. After Published this node is
     * chain-dead — the fold commit flips `OrchestratorState` to `ResetRequired`
     * (same machinery as the self-ban path); the GUI observes
     * `Orchestrator.state` until `resetApp()`. The last-device recovery-key gate
     * applies as in [removeOwnDevice].
     */
    public suspend fun removeThisDevice(recoveryKey: String? = null): Outcome<GlobalEventRefusal>

    /**
     * Remove the local account entirely (leave the network). Same teardown
     * post-condition as [removeThisDevice]. When the local account is the network
     * OWNER, [successor] is required and must be fold-valid (ACTIVE account with at
     * least one ACTIVE device, never the leaver) — the removal then hands OWNER +
     * admin to the successor atomically; otherwise `InvalidSuccessor`.
     */
    public suspend fun removeOwnAccount(successor: AccountId? = null): Outcome<GlobalEventRefusal>

    /**
     * Still-active devices whose branch-1 `AddDevice` was authored by [deviceId],
     * per the last committed fold — the cascade-ban source set for the removal UI
     * (ban-first-then-query: the set is frozen once the ban lands, docs/modules/global
     * events.md §3). A removal survivor dies only to its own `RemoveDevice`,
     * never to a second removal of its author — offer [removeOwnDevice] per
     * survivor. Read-only: no onboarding guard.
     */
    public suspend fun devicesAddedBy(deviceId: PeerId): List<PeerId>

    /**
     * Replace the local account's profile as a whole: the display name, the free-text fields and the
     * avatar and background images, built from the committed profile plus [update]'s changes (an image
     * kept stays, other committed media keys stay). A `Replace` image is imported like a message
     * attachment. Invalid input, an image over the small-file limit and a profile that would not fit the
     * network's text budget are refused before anything is written ([ProfileUpdateRefusal]); read the
     * result back through `IdentityService.profile`.
     */
    public suspend fun updateProfile(update: ProfileUpdate): Outcome<ProfileUpdateRefusal>
}
