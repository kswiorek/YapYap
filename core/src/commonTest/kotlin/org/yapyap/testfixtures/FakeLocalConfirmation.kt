package org.yapyap.testfixtures

import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.protocol.PeerId

/**
 * An [IdentityReader] whose only answer that matters is whether a device is provisional: [provisional] for every
 * device, false by default (a confirmed local device, the state every writer expects). Other reads hit an empty store.
 */
internal class FakeLocalConfirmation(var provisional: Boolean = false) : IdentityReader by InMemoryIdentityStore() {
    override suspend fun isDeviceProvisional(deviceId: PeerId): Boolean = provisional
}
