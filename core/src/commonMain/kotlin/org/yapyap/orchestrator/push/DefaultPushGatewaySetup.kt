package org.yapyap.orchestrator.push

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.crypto.store.KeyLookup
import org.yapyap.crypto.store.KeyStore
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.identity.DeviceServicesPublisher
import org.yapyap.orchestrator.runtime.push.PushGatewayConfigRefusal
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.routing.router.LocalPushGateway

/**
 * [PushGatewaySetup] over the keyring and [services], which publishes this device's list.
 */
internal class DefaultPushGatewaySetup(
    private val keyStore: KeyStore,
    private val keys: PushGatewayKeys,
    private val services: DeviceServicesPublisher,
    private val identityReader: IdentityReader,
    private val localIdentity: LocalIdentity,
    private val pushGateway: LocalPushGateway,
) : PushGatewaySetup {

    /** One change at a time: each reads the keyring and the chain before it writes either. */
    private val lock = Mutex()

    override suspend fun configureFcm(
        config: FcmClientConfig,
        serviceAccountJson: String,
    ): Outcome<PushGatewayConfigRefusal> = lock.withLock {
        if (!keys.isServiceAccount(serviceAccountJson)) {
            return@withLock Outcome.Refused(PushGatewayConfigRefusal.InvalidServiceAccountJson)
        }
        // Nobody else would tell the owner that the key doesn't work: a phone it fails to wake can't.
        when (keys.checkFcmAccess(serviceAccountJson, config.projectId)) {
            FcmAccess.GRANTED -> Unit
            FcmAccess.DENIED -> return@withLock Outcome.Refused(PushGatewayConfigRefusal.AccessDenied)
            FcmAccess.UNKNOWN -> return@withLock Outcome.Refused(PushGatewayConfigRefusal.AccessNotChecked)
        }
        val stored = when (val lookup = keyStore.lookupKey(KeySlot.PushGatewayFcmServiceAccount)) {
            is KeyLookup.Found -> lookup.key
            KeyLookup.Absent -> null
            KeyLookup.Unavailable -> return@withLock Outcome.Refused(PushGatewayConfigRefusal.KeyringUnavailable)
        }
        // Cut short, it could leave the router with the old key or the chain without the entry.
        withContext(NonCancellable) { store(config, serviceAccountJson.encodeToByteArray(), stored) }
    }

    /** Stores the key if it changed, then publishes the entry. A refused publish puts [stored] back. */
    private suspend fun store(
        config: FcmClientConfig,
        key: ByteArray,
        stored: ByteArray?,
    ): Outcome<PushGatewayConfigRefusal> {
        val replaced = !key.contentEquals(stored)
        if (replaced) {
            keyStore.putKey(KeySlot.PushGatewayFcmServiceAccount, key)
            pushGateway.reloadCredentials()
        }
        if (!publish(DeviceService.PushGateway(config))) {
            if (replaced) {
                if (stored != null) keyStore.putKey(KeySlot.PushGatewayFcmServiceAccount, stored) else removeKey()
                pushGateway.reloadCredentials()
            }
            return Outcome.Refused(PushGatewayConfigRefusal.PublishFailed(GlobalEventRefusal.NotReady))
        }
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.PUSH_GATEWAY_CHANGED,
            message = "Push gateway configured",
            fields = mapOf("fcmProjectId" to config.projectId, "serviceAccountReplaced" to replaced),
        )
        return Outcome.Published
    }

    override suspend fun disable(): Outcome<GlobalEventRefusal> = lock.withLock {
        withContext(NonCancellable) { withdraw() }
    }

    private suspend fun withdraw(): Outcome<GlobalEventRefusal> {
        val offered = DeviceService.pushGatewayIn(identityReader.getDeviceServices(localIdentity.getLocalDeviceId()))
        if (offered == null && keyStore.lookupKey(KeySlot.PushGatewayFcmServiceAccount) == KeyLookup.Absent) {
            return Outcome.Published
        }
        if (!publish(null)) return Outcome.Refused(GlobalEventRefusal.NotReady)
        removeKey()
        pushGateway.reloadCredentials()
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.PUSH_GATEWAY_CHANGED,
            message = "Push gateway disabled",
        )
        return Outcome.Published
    }

    /**
     * Makes [entry] this device's push-gateway entry, or withdraws it when null; nothing is published when the chain
     * holds that already. A refused publish is logged here; false tells the caller the change did not land.
     */
    private suspend fun publish(entry: DeviceService.PushGateway?): Boolean {
        // Unknown fields a newer version published stay with the entry they came with.
        val committed = DeviceService.pushGatewayIn(identityReader.getDeviceServices(localIdentity.getLocalDeviceId()))
        if (committed?.fcm == entry?.fcm) return true
        return try {
            services.publishPushGateway(entry)
            true
        } catch (e: DagException) {
            AppLog.warn(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.APPEND_REFUSED,
                message = "Push gateway change not published while syncing",
                fields = mapOf("reason" to e.message),
            )
            false
        }
    }

    private suspend fun removeKey() {
        if (keyStore.deleteKey(KeySlot.PushGatewayFcmServiceAccount)) return
        AppLog.warn(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.PUSH_GATEWAY_SETUP_FAILED,
            message = "The push gateway key stays in the keyring: the keyring didn't delete it",
        )
    }
}
