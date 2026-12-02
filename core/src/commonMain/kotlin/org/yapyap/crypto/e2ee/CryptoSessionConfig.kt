package org.yapyap.crypto.e2ee

import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

@Serializable
internal data class CryptoSessionConfig(
    /**
     * Keep superseded rows for late decrypt, then delete this long after supersede (`updatedAtEpochSeconds`).
     * Must exceed the router's file transfer TTL (checked in `wiring/ConfigInvariants`).
     */
    val supersededSessionRetention: Duration = 3.days,
    /** Mark a canonical ACTIVE session superseded after this idle period (future job). */
    val canonicalIdleSupersede: Duration = 14.days,
    /** This device publishes a new signed prekey once its active one is this old (docs/e2ee.md "SPK rotation"). */
    val signedPreKeyRotation: Duration = 30.days,
    /**
     * A retired signed prekey's private half is deleted this long after its successor became
     * active. Must exceed the router's envelope lifetime and file transfer TTL (checked in
     * `wiring/ConfigInvariants`), so first flights sealed before peers saw the rotation still open.
     */
    val retiredSignedPreKeyRetention: Duration = 7.days,
    /** Mark non-canonical duplicate rows superseded immediately after simultaneous-init tie-break. */
    val supersedeRogueSessionsAfterSimultaneousInit: Boolean = true,
) {
    init {
        require(supersededSessionRetention > Duration.ZERO) { "supersededSessionRetention must be > 0" }
        require(canonicalIdleSupersede > Duration.ZERO) { "canonicalIdleSupersede must be > 0" }
        require(signedPreKeyRotation > Duration.ZERO) { "signedPreKeyRotation must be > 0" }
        require(retiredSignedPreKeyRetention > Duration.ZERO) { "retiredSignedPreKeyRetention must be > 0" }
    }
}
