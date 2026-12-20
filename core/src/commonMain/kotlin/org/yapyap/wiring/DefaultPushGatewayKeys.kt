package org.yapyap.wiring

import org.yapyap.orchestrator.push.PushGatewayKeys
import org.yapyap.transport.push.FcmServiceAccount
import org.yapyap.transport.push.VapidKeyPair

/** The push gateway's key formats, as the push senders parse them (`transport/push`). */
internal class DefaultPushGatewayKeys : PushGatewayKeys {
    override suspend fun serviceAccountProjectId(serviceAccountJson: String): String? = try {
        FcmServiceAccount.parse(serviceAccountJson).projectId
    } catch (_: IllegalArgumentException) {
        null
    }

    override suspend fun newVapidPrivateKey(): ByteArray = VapidKeyPair.generate().encodePrivateKey()

    override suspend fun vapidPublicKey(privateKey: ByteArray): ByteArray? = try {
        VapidKeyPair.decodePrivateKey(privateKey).publicKey
    } catch (_: IllegalArgumentException) {
        null
    }
}
