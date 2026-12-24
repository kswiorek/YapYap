package org.yapyap.orchestrator.runtime.globalevent

/** Why a GUI-facing global-event publish was refused, the refusal of its `Outcome`. Infrastructure failures throw. */
public sealed interface GlobalEventRefusal {
    /** Local account lacks the admin flag (incl. the revocation race). */
    public data object NotAdmin : GlobalEventRefusal

    /** GLOBAL frontier unchainable, or this device not yet confirmed by the global chain — still syncing. */
    public data object NotReady : GlobalEventRefusal

    /** No such account/device row. */
    public data object TargetNotFound : GlobalEventRefusal

    /** Self-service target belongs to another account. */
    public data object NotOwnDevice : GlobalEventRefusal

    /** Newcomer onboarding in flight — the fold has not anchored the local device yet. */
    public data object OnboardingActive : GlobalEventRefusal

    /** Malformed owner-handover shapes (fail-closed, mirroring the room tier's
     * `InvalidSuccessor`): the owner leaving without a successor, an unknown/inactive/
     * device-less successor, the leaver as successor, or a successor on a non-owner leave. */
    public data object InvalidSuccessor : GlobalEventRefusal

    /** Admin op targeting the owner or the owner's devices (irrevocable — the network's
     * repair path). The owner acts on their own account via the self-service paths. */
    public data object OwnerIrrevocable : GlobalEventRefusal

    /** Removing the account's last confirmed device without proving possession of the
     * recovery key — the GUI gates this on `verifyRecoveryKey`. */
    public data object RecoveryKeyRequired : GlobalEventRefusal

    /** Target exists but its current state makes the op a fold no-op: a BANNED
     *  account, an already-admin (or owner) grant target, a non-admin revoke
     *  target. The fold stores these VERIFIED with no shadow effect — this
     *  refusal is the GUI's only feedback. Also a push target naming a device
     *  that offers no gateway of that kind: the fold would take it, but nothing
     *  would ever wake this device through it. */
    public data object TargetNotEligible : GlobalEventRefusal

    /** Admin op targeting the local account's own rows — the self-service paths
     *  ([org.yapyap.orchestrator.runtime.account.AccountService]) own those and
     *  carry gates the admin path cannot: the owner-handover successor and the
     *  last-device recovery key. */
    public data object SelfServiceRequired : GlobalEventRefusal

    /** A network policy url that is neither empty nor https, or longer than the event allows. */
    public data object InvalidPolicyUrl : GlobalEventRefusal
}
