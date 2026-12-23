package org.yapyap.orchestrator.runtime.account

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.crypto.identity.IdentityProvisioning
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.file.ProfileImageImporter
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.MetadataTextProblem
import org.yapyap.orchestrator.metadata.metadataTextProblem
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.store.MetadataReader
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MetadataBounds
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.routing.router.Audience

/**
 * Self-service control plane (GUI-facing remove-own-device / remove-this-device /
 * remove-own-account, plus the cascade-ban source query). Stateless: every method is a
 * one-shot suspend call — no `StateFlow` of its own, no collector, no `start`/`stop`.
 *
 * Thin fail-fast wrappers over the [GlobalEventProjector] publish calls (same pattern as
 * the sponsor side of the onboarding service): the projector appends to the global DAG,
 * folds, and broadcasts. The fold itself *ignores* authorization-invalid events silently
 * (stored VERIFIED, no shadow effect), so these pre-checks are the GUI's only refusal
 * feedback — every domain refusal is a value returned BEFORE any write; generic throws
 * are reserved for infrastructure failures.
 */
internal class DefaultAccountService(
    private val projector: GlobalEventProjector,
    private val localIdentity: LocalIdentity,
    private val identityReader: IdentityReader,
    private val identityProvisioning: IdentityProvisioning,
    private val onboardingState: StateFlow<OnboardingState>,
    private val metadata: MetadataReader,
    private val imageImporter: ProfileImageImporter,
    private val orchestratorConfig: StateFlow<OrchestratorConfig>,
) : AccountService {

    override suspend fun removeOwnDevice(deviceId: PeerId, recoveryKey: String?): Outcome<GlobalEventRefusal> {
        // 1. Onboarding: the fold has not anchored the local device yet — a removal now
        //    would be ignored (unresolvable author) or garbage (detached root). Fail fast.
        if (onboardingState.value.inProgress) return Outcome.Refused(GlobalEventRefusal.OnboardingActive)
        // 2. The local device goes down the self-removal path (different post-condition:
        //    this node becomes chain-dead), never the sibling path.
        if (deviceId == localIdentity.getLocalDeviceId()) return removeThisDevice(recoveryKey)
        // 3. Ownership: the fold's RemoveDevice(own) branch requires the signer to belong
        //    to the target's account — check it here so the GUI gets a refusal, not a
        //    silent no-op reported as Published.
        val owner = identityReader.getAccountIdForDevice(deviceId)
            ?: return Outcome.Refused(GlobalEventRefusal.TargetNotFound)
        if (owner != localIdentity.getLocalAccountId()) {
            return Outcome.Refused(GlobalEventRefusal.NotOwnDevice)
        }
        // 4. Provisional target: its AddDevice has not folded here yet, so the removal
        //    would be ignored. On an established node this is an invariant assertion —
        //    peer rows are committed non-provisional by the fold, never seeded.
        if (identityReader.isDeviceProvisional(deviceId)) {
            return Outcome.Refused(GlobalEventRefusal.NotReady)
        }
        // 5. Last-device gate: removing the account's last confirmed device without
        //    proving possession of the recovery key bricks the account once the key is
        //    lost too. The fold would honor the removal — this gate is self-harm
        //    prevention, not authorization (a bypass bricks only the caller's account).
        lastDeviceRefusal(owner, deviceId, recoveryKey)?.let { return it }

        return publish { projector.publishRemoveDevice(deviceId) }
    }

    override suspend fun removeThisDevice(recoveryKey: String?): Outcome<GlobalEventRefusal> {
        if (onboardingState.value.inProgress) return Outcome.Refused(GlobalEventRefusal.OnboardingActive)
        val localDeviceId = localIdentity.getLocalDeviceId()
        // Unanchored local device (still provisional): the fold has no AddDevice for us,
        // so the removal would be ignored.
        if (identityReader.isDeviceProvisional(localDeviceId)) {
            return Outcome.Refused(GlobalEventRefusal.NotReady)
        }
        lastDeviceRefusal(localIdentity.getLocalAccountId(), localDeviceId, recoveryKey)?.let { return it }

        // Published means the local fold already committed our tombstone: the
        // orchestrator's stateChanges collector flips OrchestratorState to ResetRequired
        // asynchronously — the GUI observes Orchestrator.state, not this return value.
        return publish { projector.publishRemoveDevice(localDeviceId) }
    }

    override suspend fun removeOwnAccount(successor: AccountId?): Outcome<GlobalEventRefusal> {
        if (onboardingState.value.inProgress) return Outcome.Refused(GlobalEventRefusal.OnboardingActive)
        // Device-anchored implies account-anchored: the fold commits AddAccount and
        // AddDevice together, so one provisional predicate covers both.
        if (identityReader.isDeviceProvisional(localIdentity.getLocalDeviceId())) {
            return Outcome.Refused(GlobalEventRefusal.NotReady)
        }
        // Owner handover gate: the owner's own leave without a fold-valid successor is a
        // fold no-op (the owner slot is never empty) — refuse here so the GUI can prompt
        // for one instead of reporting a silent Published.
        if (identityReader.isLocalAccountOwner()) {
            if (!isFoldValidSuccessor(successor)) {
                return Outcome.Refused(GlobalEventRefusal.InvalidSuccessor)
            }
        } else if (successor != null) {
            // The successor field is owner-only: a non-owner leave carrying one is
            // ignored whole by the fold (no smuggling) — refuse it here.
            return Outcome.Refused(GlobalEventRefusal.InvalidSuccessor)
        }

        return publish { projector.publishRemoveAccount(localIdentity.getLocalAccountId(), successor) }
    }

    private suspend fun publish(call: suspend () -> Unit): Outcome<GlobalEventRefusal> =
        try {
            call()
            Outcome.Published
        } catch (_: DagException) {
            Outcome.Refused(GlobalEventRefusal.NotReady)
        }

    override suspend fun devicesAddedBy(deviceId: PeerId): List<PeerId> =
        projector.activeDevicesAddedBy(deviceId)

    override suspend fun updateProfile(update: ProfileUpdate): Outcome<ProfileUpdateRefusal> {
        if (onboardingState.value.inProgress) return Outcome.Refused(ProfileUpdateRefusal.NotReady)
        val entries = listOf(MetadataEntry(MetadataBounds.NAME_KEY, update.displayName)) +
                update.fields.map { (key, value) -> MetadataEntry(key, value) }
        validateText(entries)?.let { return Outcome.Refused(it) }

        val changes =
            mapOf(MetadataBounds.AVATAR_KEY to update.avatar, MetadataBounds.BACKGROUND_KEY to update.background)
        val replacements =
            changes.mapNotNull { (key, change) -> (change as? ProfileImageChange.Replace)?.let { key to it.file } }
        val kept = metadata.mediaOf(MetadataSubject.Account(localIdentity.getLocalAccountId()), RoomId.GLOBAL)
            .filter { changes[it.key] == null || changes[it.key] == ProfileImageChange.Keep }
            .map { MediaEntry(it.key, it.ref) }

        val refusal = try {
            imageImporter.publish(replacements.toMap()) { imported ->
                projector.publishUpdateAccountMetadata(entries, kept + imported)
            }
        } catch (e: DagException) {
            AppLog.warn(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.APPEND_REFUSED,
                message = "Profile update refused while syncing",
                fields = mapOf("reason" to e.message),
            )
            return Outcome.Refused(ProfileUpdateRefusal.NotReady)
        }
        return if (refusal == null) Outcome.Published else Outcome.Refused(ProfileUpdateRefusal.Image(refusal))
    }

    /**
     * The honest-client text checks, mirroring what the fold would otherwise drop silently. The name never
     * counts against the budget; the fields are refused when the commit would drop any of them.
     */
    private fun validateText(entries: List<MetadataEntry>): ProfileUpdateRefusal? =
        when (metadataTextProblem(entries, allowNullValues = false, orchestratorConfig.value.metadataBudgetBytes)) {
            null -> null
            MetadataTextProblem.NAME -> ProfileUpdateRefusal.InvalidName
            MetadataTextProblem.FIELDS -> ProfileUpdateRefusal.InvalidFieldKey
            MetadataTextProblem.OVER_BUDGET -> ProfileUpdateRefusal.FieldsOverBudget
        }

    /**
     * The last-device recovery-key gate: null when the target is not the account's last
     * confirmed user device (siblings survive — recovery stays possible) or when [recoveryKey]
     * proves possession of the account recovery key; `RecoveryKeyRequired` otherwise.
     * Advisory like every pre-check here — the fold is authoritative.
     */
    private suspend fun lastDeviceRefusal(
        accountId: AccountId,
        target: PeerId,
        recoveryKey: String?,
    ): Outcome<GlobalEventRefusal>? {
        // A relay is no way back into the account: only a device a person uses counts.
        val hasConfirmedSibling = identityReader.getAllPeerDevicesForAccount(accountId, Audience.USERS)
            .any { it != target && !identityReader.isDeviceProvisional(it) }
        if (hasConfirmedSibling) return null
        if (recoveryKey != null && identityProvisioning.verifyRecoveryKey(recoveryKey)) return null
        return Outcome.Refused(GlobalEventRefusal.RecoveryKeyRequired)
    }

    /**
     * Advisory mirror of the fold's handover validity: ACTIVE successor, never the leaver,
     * holding at least one confirmed user device (not only relays). The fold decides; this only shapes GUI feedback.
     */
    private suspend fun isFoldValidSuccessor(successor: AccountId?): Boolean {
        if (successor == null || successor == localIdentity.getLocalAccountId()) return false
        if (identityReader.getAccountStatus(successor) != IdentityStatus.ACTIVE) return false
        return identityReader.getAllPeerDevicesForAccount(successor, Audience.USERS)
            .any { !identityReader.isDeviceProvisional(it) }
    }
}
