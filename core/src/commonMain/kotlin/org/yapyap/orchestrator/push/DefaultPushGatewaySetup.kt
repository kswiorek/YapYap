package org.yapyap.orchestrator.push

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.crypto.store.KeyLookup
import org.yapyap.crypto.store.KeyStore
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.push.PushGatewayConfigRefusal
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.routing.router.LocalPushGateway

/**
 * The push gateway's setup over the OS keyring ([keyStore]) and the global chain ([projector]). Keys are written
 * before the entry that names them is published, and the router's [pushGateway] is told to read them again, so no
 * member sees a gateway entry its keys can't serve yet.
 */
internal class DefaultPushGatewaySetup(
    private val keyStore: KeyStore,
    private val keys: PushGatewayKeys,
    private val projector: GlobalEventProjector,
    private val identityReader: IdentityReader,
    private val localIdentity: LocalIdentity,
    private val pushGateway: LocalPushGateway,
) : PushGatewaySetup {

    /** One change at a time: each reads the keyring and the chain before it writes either. */
    private val lock = Mutex()

    /** The two slots as the keyring answered; null where a slot is empty. */
    private class Stored(val serviceAccount: ByteArray?, val vapidPrivateKey: ByteArray?)

    /** The VAPID key a change uses; [created] when it was made for this change and is not stored yet. */
    private class VapidKey(val privateKey: ByteArray, val publicKey: ByteArray, val created: Boolean)

    override suspend fun configureFcm(
        projectId: String,
        applicationId: String,
        apiKey: String,
        gcmSenderId: String,
        serviceAccountJson: String,
    ): Outcome<PushGatewayConfigRefusal> = lock.withLock {
        configureFcmLocked(projectId, applicationId, apiKey, gcmSenderId, serviceAccountJson)
    }

    override suspend fun enableVapidOnly(): Outcome<PushGatewayConfigRefusal> = lock.withLock { enableVapidOnlyLocked() }

    override suspend fun disable(): Outcome<GlobalEventRefusal> = lock.withLock { disableLocked() }

    override suspend fun reconcile() {
        lock.withLock { reconcileLocked() }
    }

    private suspend fun configureFcmLocked(
        projectId: String,
        applicationId: String,
        apiKey: String,
        gcmSenderId: String,
        serviceAccountJson: String,
    ): Outcome<PushGatewayConfigRefusal> {
        if (!isConfirmed()) return Outcome.Refused(PushGatewayConfigRefusal.NotOnboarded)
        val config = try {
            FcmClientConfig(projectId, applicationId, apiKey, gcmSenderId)
        } catch (_: IllegalArgumentException) {
            return Outcome.Refused(PushGatewayConfigRefusal.InvalidFcmConfig)
        }
        val accountProject = keys.serviceAccountProjectId(serviceAccountJson)
            ?: return Outcome.Refused(PushGatewayConfigRefusal.InvalidServiceAccountJson)
        if (accountProject != config.projectId) return Outcome.Refused(PushGatewayConfigRefusal.ProjectIdMismatch)
        val stored = readStored() ?: return Outcome.Refused(PushGatewayConfigRefusal.KeyringUnavailable)
        val vapid = vapidKeyFor(stored)
        return apply(
            stored = stored,
            serviceAccount = serviceAccountJson.encodeToByteArray(),
            vapid = vapid,
            entry = DeviceService.PushGateway(config, vapid.publicKey),
        )
    }

    private suspend fun enableVapidOnlyLocked(): Outcome<PushGatewayConfigRefusal> {
        if (!isConfirmed()) return Outcome.Refused(PushGatewayConfigRefusal.NotOnboarded)
        val stored = readStored() ?: return Outcome.Refused(PushGatewayConfigRefusal.KeyringUnavailable)
        val vapid = vapidKeyFor(stored)
        val outcome = apply(stored, serviceAccount = null, vapid, DeviceService.PushGateway(null, vapid.publicKey))
        // The project is withdrawn now, so its key has no use left.
        if (outcome == Outcome.Published && stored.serviceAccount != null) {
            remove(KeySlot.PushGatewayFcmServiceAccount)
            pushGateway.reloadCredentials()
        }
        return outcome
    }

    private suspend fun disableLocked(): Outcome<GlobalEventRefusal> {
        if (!isConfirmed()) return Outcome.Refused(GlobalEventRefusal.NotReady)
        val services = committedServices()
        if (gatewayOf(services) != null) {
            try {
                publishServices(services, entry = null)
            } catch (e: DagException) {
                refused(e)
                return Outcome.Refused(GlobalEventRefusal.NotReady)
            }
        }
        remove(KeySlot.PushGatewayFcmServiceAccount)
        remove(KeySlot.PushGatewayVapidPrivate)
        pushGateway.reloadCredentials()
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.PUSH_GATEWAY_CHANGED,
            message = "Push gateway disabled",
        )
        return Outcome.Published
    }

    private suspend fun reconcileLocked() {
        if (!isConfirmed()) return
        val services = committedServices()
        val entry = gatewayOf(services) ?: return
        val account = keyStore.lookupKey(KeySlot.PushGatewayFcmServiceAccount)
        val vapid = keyStore.lookupKey(KeySlot.PushGatewayVapidPrivate)
        if (account == KeyLookup.Unavailable || vapid == KeyLookup.Unavailable) {
            // A miss now proves nothing about the keys, and withdrawing the gateway on it would be wrong.
            AppLog.warn(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.PUSH_GATEWAY_SETUP_FAILED,
                message = "Push gateway not checked against the keyring: the keyring didn't answer",
            )
            return
        }
        val fcm = entry.fcm?.takeIf { config ->
            keyOf(account)?.let { keys.serviceAccountProjectId(it.decodeToString()) } == config.projectId
        }
        val vapidPublicKey = entry.vapidPublicKey?.let { keyOf(vapid)?.let { key -> keys.vapidPublicKey(key) } }
        if (fcm == entry.fcm && vapidPublicKey contentEquals entry.vapidPublicKey) return
        val kept = if (fcm == null && vapidPublicKey == null) {
            null
        } else {
            DeviceService.PushGateway(fcm, vapidPublicKey, entry.unknownExtensions)
        }
        try {
            publishServices(services, kept)
        } catch (e: DagException) {
            refused(e)
            return
        }
        AppLog.warn(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.PUSH_GATEWAY_CHANGED,
            message = "Push gateway entry brought in line with the keys the keyring holds",
            fields = mapOf(
                "fcmWithdrawn" to (entry.fcm != null && fcm == null),
                "vapidWithdrawn" to (entry.vapidPublicKey != null && vapidPublicKey == null),
                "vapidKeyReplaced" to (vapidPublicKey != null && !(vapidPublicKey contentEquals entry.vapidPublicKey)),
                "gatewayWithdrawn" to (kept == null),
            ),
        )
    }

    /**
     * Stores the keys that change, then publishes [entry] unless the chain holds it already. A refused publish puts
     * the keyring back as [stored] had it.
     */
    private suspend fun apply(
        stored: Stored,
        serviceAccount: ByteArray?,
        vapid: VapidKey,
        entry: DeviceService.PushGateway,
    ): Outcome<PushGatewayConfigRefusal> {
        val services = committedServices()
        val publish = gatewayOf(services) != entry
        val newAccount = serviceAccount?.takeUnless { it.contentEquals(stored.serviceAccount) }
        if (!publish && newAccount == null && !vapid.created) return Outcome.Published
        newAccount?.let { keyStore.putKey(KeySlot.PushGatewayFcmServiceAccount, it) }
        if (vapid.created) keyStore.putKey(KeySlot.PushGatewayVapidPrivate, vapid.privateKey)
        pushGateway.reloadCredentials()
        if (publish) {
            try {
                publishServices(services, entry)
            } catch (e: DagException) {
                if (newAccount != null) restore(KeySlot.PushGatewayFcmServiceAccount, stored.serviceAccount)
                if (vapid.created) restore(KeySlot.PushGatewayVapidPrivate, stored.vapidPrivateKey)
                pushGateway.reloadCredentials()
                refused(e)
                return Outcome.Refused(PushGatewayConfigRefusal.PublishFailed(GlobalEventRefusal.NotReady))
            }
        }
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.PUSH_GATEWAY_CHANGED,
            message = "Push gateway configured",
            fields = mapOf(
                "fcmProjectId" to entry.fcm?.projectId,
                "serviceAccountReplaced" to (newAccount != null),
                "vapidKeyCreated" to vapid.created,
            ),
        )
        return Outcome.Published
    }

    private suspend fun isConfirmed(): Boolean = !identityReader.isDeviceProvisional(localIdentity.getLocalDeviceId())

    private suspend fun committedServices(): List<DeviceService> =
        identityReader.getActiveDeviceServices()[localIdentity.getLocalDeviceId()].orEmpty()

    private fun gatewayOf(services: List<DeviceService>): DeviceService.PushGateway? =
        services.filterIsInstance<DeviceService.PushGateway>().firstOrNull()

    /** Publishes this device's whole list: [committed] with its push-gateway entry replaced by [entry], or left out. */
    private suspend fun publishServices(committed: List<DeviceService>, entry: DeviceService.PushGateway?) {
        val others = committed.filterNot { it is DeviceService.PushGateway }
        projector.publishSetDeviceServices((others + listOfNotNull(entry)).sortedBy { it.kindWire })
    }

    /** Both slots, or null when the keyring didn't answer for either. */
    private suspend fun readStored(): Stored? {
        val account = keyStore.lookupKey(KeySlot.PushGatewayFcmServiceAccount)
        val vapid = keyStore.lookupKey(KeySlot.PushGatewayVapidPrivate)
        if (account == KeyLookup.Unavailable || vapid == KeyLookup.Unavailable) return null
        return Stored(keyOf(account), keyOf(vapid))
    }

    private fun keyOf(lookup: KeyLookup): ByteArray? = when (lookup) {
        is KeyLookup.Found -> lookup.key
        KeyLookup.Absent,
        KeyLookup.Unavailable,
            -> null
    }

    /** The stored VAPID key when it is usable, else a new one; a gateway always signs its WebPush posts. */
    private suspend fun vapidKeyFor(stored: Stored): VapidKey {
        stored.vapidPrivateKey?.let { key ->
            keys.vapidPublicKey(key)?.let { return VapidKey(key, it, created = false) }
        }
        val key = keys.newVapidPrivateKey()
        val publicKey = checkNotNull(keys.vapidPublicKey(key)) { "a new VAPID key must be usable" }
        return VapidKey(key, publicKey, created = true)
    }

    private suspend fun restore(slot: KeySlot, previous: ByteArray?) {
        if (previous != null) keyStore.putKey(slot, previous) else remove(slot)
    }

    private suspend fun remove(slot: KeySlot) {
        if (keyStore.deleteKey(slot)) return
        AppLog.warn(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.PUSH_GATEWAY_SETUP_FAILED,
            message = "A push gateway key stays in the keyring: the keyring didn't delete it",
            fields = mapOf("slot" to slot.keyringName),
        )
    }

    private fun refused(e: DagException) {
        AppLog.warn(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.APPEND_REFUSED,
            message = "Push gateway change not published while syncing",
            fields = mapOf("reason" to e.message),
        )
    }
}
