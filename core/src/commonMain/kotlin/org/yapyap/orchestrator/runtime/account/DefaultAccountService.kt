package org.yapyap.orchestrator.runtime.account

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.yapyap.crypto.identity.IdentityProvisioning
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.file.OutgoingAttachments
import org.yapyap.orchestrator.file.PrepareResult
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.PROFILE_IMAGE_MIME_TYPES
import org.yapyap.orchestrator.metadata.admitWithinBudget
import org.yapyap.orchestrator.onboarding.isWaitingOnboarding
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventOutcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.orchestrator.store.MetadataReader
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MetadataBounds
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.hasEntryShapeProblems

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
    private val attachments: OutgoingAttachments,
    private val fileAccess: FileAccess,
    private val smallFileMaxBytes: StateFlow<Long>,
    private val orchestratorConfig: StateFlow<OrchestratorConfig>,
) : AccountService {

    override suspend fun removeOwnDevice(deviceId: PeerId, recoveryKey: String?): GlobalEventOutcome {
        // 1. Onboarding: the fold has not anchored the local device yet — a removal now
        //    would be ignored (unresolvable author) or garbage (detached root). Fail fast.
        if (isOnboardingActive()) return GlobalEventOutcome.Refused(GlobalEventRefusal.OnboardingActive)
        // 2. The local device goes down the self-removal path (different post-condition:
        //    this node becomes chain-dead), never the sibling path.
        if (deviceId == localIdentity.getLocalDeviceId()) return removeThisDevice(recoveryKey)
        // 3. Ownership: the fold's RemoveDevice(own) branch requires the signer to belong
        //    to the target's account — check it here so the GUI gets a refusal, not a
        //    silent no-op reported as Published.
        val owner = identityReader.getAccountIdForDevice(deviceId)
            ?: return GlobalEventOutcome.Refused(GlobalEventRefusal.TargetNotFound)
        if (owner != localIdentity.getLocalAccountId()) {
            return GlobalEventOutcome.Refused(GlobalEventRefusal.NotOwnDevice)
        }
        // 4. Provisional target: its AddDevice has not folded here yet, so the removal
        //    would be ignored. On an established node this is an invariant assertion —
        //    peer rows are committed non-provisional by the fold, never seeded.
        if (identityReader.isDeviceProvisional(deviceId)) {
            return GlobalEventOutcome.Refused(GlobalEventRefusal.NotReady)
        }
        // 5. Last-device gate: removing the account's last confirmed device without
        //    proving possession of the recovery key bricks the account once the key is
        //    lost too. The fold would honor the removal — this gate is self-harm
        //    prevention, not authorization (a bypass bricks only the caller's account).
        lastDeviceRefusal(owner, deviceId, recoveryKey)?.let { return it }

        try {
            projector.publishRemoveDevice(deviceId)
        } catch (_: DagException.FrontierUnavailable) {
            return GlobalEventOutcome.Refused(GlobalEventRefusal.NotReady)
        }
        return GlobalEventOutcome.Published
    }

    override suspend fun removeThisDevice(recoveryKey: String?): GlobalEventOutcome {
        if (isOnboardingActive()) return GlobalEventOutcome.Refused(GlobalEventRefusal.OnboardingActive)
        val localDeviceId = localIdentity.getLocalDeviceId()
        // Unanchored local device (still provisional): the fold has no AddDevice for us,
        // so the removal would be ignored.
        if (identityReader.isDeviceProvisional(localDeviceId)) {
            return GlobalEventOutcome.Refused(GlobalEventRefusal.NotReady)
        }
        lastDeviceRefusal(localIdentity.getLocalAccountId(), localDeviceId, recoveryKey)?.let { return it }

        try {
            projector.publishRemoveDevice(localDeviceId)
        } catch (_: DagException.FrontierUnavailable) {
            return GlobalEventOutcome.Refused(GlobalEventRefusal.NotReady)
        }
        // Published means the local fold already committed our tombstone: the
        // orchestrator's stateChanges collector flips OrchestratorState to ResetRequired
        // asynchronously — the GUI observes Orchestrator.state, not this return value.
        return GlobalEventOutcome.Published
    }

    override suspend fun removeOwnAccount(successor: AccountId?): GlobalEventOutcome {
        if (isOnboardingActive()) return GlobalEventOutcome.Refused(GlobalEventRefusal.OnboardingActive)
        // Device-anchored implies account-anchored: the fold commits AddAccount and
        // AddDevice together, so one provisional predicate covers both.
        if (identityReader.isDeviceProvisional(localIdentity.getLocalDeviceId())) {
            return GlobalEventOutcome.Refused(GlobalEventRefusal.NotReady)
        }
        // Owner handover gate: the owner's own leave without a fold-valid successor is a
        // fold no-op (the owner slot is never empty) — refuse here so the GUI can prompt
        // for one instead of reporting a silent Published.
        if (identityReader.isLocalAccountOwner()) {
            if (!isFoldValidSuccessor(successor)) {
                return GlobalEventOutcome.Refused(GlobalEventRefusal.InvalidSuccessor)
            }
        } else if (successor != null) {
            // The successor field is owner-only: a non-owner leave carrying one is
            // ignored whole by the fold (no smuggling) — refuse it here.
            return GlobalEventOutcome.Refused(GlobalEventRefusal.InvalidSuccessor)
        }

        try {
            projector.publishRemoveAccount(localIdentity.getLocalAccountId(), successor)
        } catch (_: DagException.FrontierUnavailable) {
            return GlobalEventOutcome.Refused(GlobalEventRefusal.NotReady)
        }
        return GlobalEventOutcome.Published
    }

    override suspend fun devicesAddedBy(deviceId: PeerId): List<PeerId> =
        projector.activeDevicesAddedBy(deviceId)

    override suspend fun updateProfile(update: ProfileUpdate): ProfileUpdateResult {
        if (isOnboardingActive()) return refused(ProfileUpdateRefusal.NotReady)
        val entries = listOf(MetadataEntry(MetadataBounds.NAME_KEY, update.displayName)) +
                update.fields.map { (key, value) -> MetadataEntry(key, value) }
        validateText(entries)?.let { return refused(it) }

        val changes =
            mapOf(MetadataBounds.AVATAR_KEY to update.avatar, MetadataBounds.BACKGROUND_KEY to update.background)
        val replacements =
            changes.mapNotNull { (key, change) -> (change as? ProfileImageChange.Replace)?.let { key to it.file } }
        replacements.forEach { (_, file) -> imageRefusal(file)?.let { return refused(it) } }

        val imported = importImages(replacements)
        val prepared = imported.prepared
        if (imported is ImageImport.Failed) {
            releasePrepared(prepared)
            return refused(imported.refusal)
        }
        val kept = metadata.mediaOf(MetadataSubject.Account(localIdentity.getLocalAccountId()), RoomId.GLOBAL)
            .filter { changes[it.key] == null || changes[it.key] == ProfileImageChange.Keep }
            .map { MediaEntry(it.key, it.ref) }
        val media = kept + (imported as ImageImport.Done).entries

        try {
            projector.publishUpdateAccountMetadata(entries, media)
        } catch (_: DagException.FrontierUnavailable) {
            releasePrepared(prepared)
            return refused(ProfileUpdateRefusal.NotReady)
        } catch (e: Exception) {
            releasePrepared(prepared)
            throw e
        }
        withContext(NonCancellable) { attachments.confirm(prepared) }
        return ProfileUpdateResult.Published
    }

    private fun refused(reason: ProfileUpdateRefusal) = ProfileUpdateResult.Refused(reason)

    /**
     * The honest-client text checks, mirroring what the fold would otherwise drop silently. The name never
     * counts against the budget; the fields are refused when the commit would drop any of them.
     */
    private fun validateText(entries: List<MetadataEntry>): ProfileUpdateRefusal? {
        if (entries.take(1).hasEntryShapeProblems(allowNullValues = false)) return ProfileUpdateRefusal.InvalidName
        val fields = entries.drop(1)
        if (fields.any { it.key == MetadataBounds.NAME_KEY } || fields.hasEntryShapeProblems(allowNullValues = false)) {
            return ProfileUpdateRefusal.InvalidFieldKey
        }
        val admitted = admitWithinBudget(fields, orchestratorConfig.value.metadataBudgetBytes)
        return ProfileUpdateRefusal.FieldsOverBudget.takeIf { admitted.size < fields.size }
    }

    private suspend fun imageRefusal(file: PickedFile): ProfileUpdateRefusal? {
        if (file.mimeType !in PROFILE_IMAGE_MIME_TYPES) return ProfileUpdateRefusal.ImageUnreadable
        val size = fileAccess.size(file.source) ?: return ProfileUpdateRefusal.ImageUnreadable
        return ProfileUpdateRefusal.ImageTooLarge.takeIf { size > smallFileMaxBytes.value }
    }

    /** Imports [replacements] through the attachment path; whatever it pinned is in the result either way. */
    private suspend fun importImages(replacements: List<Pair<String, PickedFile>>): ImageImport {
        if (replacements.isEmpty()) return ImageImport.Done(emptyList(), emptyList())
        val results = attachments.prepare(replacements.map { it.second }) { _, _, _ -> }
        val prepared = results.filterIsInstance<PrepareResult.Prepared>().map { it.attachment }
        results.filterIsInstance<PrepareResult.Refused>().firstOrNull()?.let { failure ->
            val refusal = when (failure.refusal) {
                SendRefusal.NoSpace -> ProfileUpdateRefusal.NoSpace
                SendRefusal.FileUnreadable, SendRefusal.SendFailed, SendRefusal.NotMember,
                SendRefusal.TooLarge, SendRefusal.HistoryIncomplete, SendRefusal.NotPermitted ->
                    ProfileUpdateRefusal.ImageUnreadable
            }
            return ImageImport.Failed(prepared, refusal)
        }
        val entries = replacements.zip(prepared) { (key, _), attachment ->
            val mimeType =
                attachment.mimeType ?: return ImageImport.Failed(prepared, ProfileUpdateRefusal.ImageUnreadable)
            MediaEntry(key, MediaRef(attachment.fileId, mimeType, attachment.totalBytes, attachment.pixelSize))
        }
        return ImageImport.Done(prepared, entries)
    }

    /** The outcome of importing the replaced images; [prepared] holds every file pinned, to be confirmed or released. */
    private sealed interface ImageImport {
        val prepared: List<DagPayload.Attachment>

        class Done(override val prepared: List<DagPayload.Attachment>, val entries: List<MediaEntry>) : ImageImport

        class Failed(override val prepared: List<DagPayload.Attachment>, val refusal: ProfileUpdateRefusal) :
            ImageImport
    }

    private suspend fun releasePrepared(prepared: List<DagPayload.Attachment>) =
        withContext(NonCancellable) { attachments.release(prepared) }

    /**
     * The last-device recovery-key gate: null when the target is not the account's last
     * confirmed device (siblings survive — recovery stays possible) or when [recoveryKey]
     * proves possession of the account recovery key; `RecoveryKeyRequired` otherwise.
     * Advisory like every pre-check here — the fold is authoritative.
     */
    private suspend fun lastDeviceRefusal(
        accountId: AccountId,
        target: PeerId,
        recoveryKey: String?,
    ): GlobalEventOutcome.Refused? {
        val hasConfirmedSibling = identityReader.getAllPeerDevicesForAccount(accountId)
            .any { it != target && !identityReader.isDeviceProvisional(it) }
        if (hasConfirmedSibling) return null
        if (recoveryKey != null && identityProvisioning.verifyRecoveryKey(recoveryKey)) return null
        return GlobalEventOutcome.Refused(GlobalEventRefusal.RecoveryKeyRequired)
    }

    /**
     * Advisory mirror of the fold's handover validity: ACTIVE successor, never the leaver,
     * holding at least one confirmed device. The fold decides; this only shapes GUI feedback.
     */
    private suspend fun isFoldValidSuccessor(successor: AccountId?): Boolean {
        if (successor == null || successor == localIdentity.getLocalAccountId()) return false
        if (identityReader.getAccountStatus(successor) != IdentityStatus.ACTIVE) return false
        return identityReader.getAllPeerDevicesForAccount(successor)
            .any { !identityReader.isDeviceProvisional(it) }
    }

    private fun isOnboardingActive(): Boolean = onboardingState.value.isWaitingOnboarding()
}
