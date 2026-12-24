package org.yapyap.orchestrator.runtime.identity

import org.yapyap.crypto.identity.SignedPreKeyRotation
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.protocol.IdentityStatus

/**
 * Maintenance task publishing this device's signed-prekey rotations (docs/modules/e2ee.md "SPK rotation"):
 * when one is due, appends `SetSignedPreKey` to the global chain; the fold activates it. Runs only
 * once the local device is confirmed and active on the chain — a provisional or banned device's
 * rotation would be void. A failed publish leaves the prekey unpublished and is retried next tick.
 */
internal class SignedPreKeyPublisher(
    private val rotation: SignedPreKeyRotation,
    private val projector: GlobalEventProjector,
    private val identityReader: IdentityReader,
) {
    suspend fun run() {
        val local = identityReader.getLocalDeviceIdentity() ?: return
        if (identityReader.getDeviceStatus(local.deviceId) != IdentityStatus.ACTIVE) return
        if (identityReader.isDeviceProvisional(local.deviceId)) return
        val spk = rotation.dueForPublication() ?: return
        projector.publishSetSignedPreKey(spk)
        rotation.markPublished(spk.id)
    }
}
