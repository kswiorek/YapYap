package org.yapyap

import org.yapyap.orchestrator.runtime.push.PushGatewayView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.FcmClientConfig

val PROJECT_A = FcmClientConfig("project-a", "1:111:android:aaa", "AIza-a", "111")
val PROJECT_B = FcmClientConfig("project-b", "1:222:android:bbb", "AIza-b", "222")
const val VAPID_KEY = "BVapidKeyOfTheGatewayAsUnpaddedBase64UrlOfTheUncompressedPointEightySevenCharsLong12345"
const val NTFY = "io.heckel.ntfy"
const val SUNUP = "org.unifiedpush.distributor.sunup"

fun gateway(id: String, fcm: FcmClientConfig? = null, vapid: String? = null): PushGatewayView =
    PushGatewayView(PeerId(id), AccountId("owner-$id"), "Owner $id", fcm, vapid)

fun endpoint(url: String): UnifiedPushEndpoint = UnifiedPushEndpoint(url, ByteArray(65) { 4 }, ByteArray(16) { 1 })

/**
 * An [FcmBridge] with Firebase's one rule: a process initializes one project. [token] is what it issues; [deletes]
 * counts deleted tokens.
 */
class FakeFcmBridge(var available: Boolean = true, var token: FcmToken = FcmToken.Issued("token-1")) : FcmBridge {
    val initialized = mutableListOf<FcmClientConfig>()
    var tokenRequests = 0
        private set
    var deletes = 0
        private set

    override fun isAvailable(): Boolean = available

    override fun initialize(config: FcmBridgeConfig) {
        check(initialized.isEmpty()) { "Firebase takes one project per process" }
        initialized += FcmClientConfig(config.projectId, config.applicationId, config.apiKey, config.gcmSenderId)
    }

    override suspend fun token(): FcmToken {
        check(initialized.isNotEmpty()) { "No Firebase project initialized" }
        tokenRequests++
        return token
    }

    override suspend fun deleteToken() {
        deletes++
    }
}

/** A [UnifiedPushBridge] with [installed] distributors; [registrations] records every registration sent. */
class FakeUnifiedPushBridge(
    var installed: List<String> = listOf(NTFY),
    var default: String? = installed.singleOrNull(),
) : UnifiedPushBridge {
    val registrations = mutableListOf<Pair<String, String?>>()
    var unregisters = 0
        private set

    override fun distributors(): List<String> = installed

    override fun defaultDistributor(): String? = default

    override fun register(distributor: String, vapidPublicKey: String?) {
        registrations += distributor to vapidPublicKey
    }

    override fun unregister() {
        unregisters++
    }
}

class MemoryPushRegistrationStore(var stored: PushRegistration = PushRegistration()) : PushRegistrationStore {
    override fun read(): PushRegistration = stored

    override fun write(registration: PushRegistration) {
        stored = registration
    }
}
