@file:OptIn(InternalCoroutinesApi::class)

package org.yapyap.testfixtures

import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.PushWakeUrgency
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.push.PushGatewayService
import org.yapyap.routing.push.PushWakeDispatcher
import org.yapyap.routing.push.port.PushGatewayCredentialsProvider
import org.yapyap.routing.router.LocalPushGateway
import org.yapyap.routing.router.PushGatewayStats
import org.yapyap.transport.push.FcmClient
import org.yapyap.transport.push.FcmServiceAccount
import org.yapyap.transport.push.PushSendResult
import org.yapyap.transport.push.VapidKeyPair
import org.yapyap.transport.push.WebPushClient
import kotlin.time.Duration

/** Push wake dispatcher that records each wake and sends nothing. */
internal class RecordingPushWakeDispatcher : PushWakeDispatcher {
    private val lock = SynchronizedObject()
    private val recorded = mutableListOf<Pair<PeerId, PushWakeUrgency>>()

    /** Every wake asked for, in order. */
    val wakes: List<Pair<PeerId, PushWakeUrgency>> get() = synchronized(lock) { recorded.toList() }

    override fun wake(device: PeerId, urgency: PushWakeUrgency) {
        synchronized(lock) { recorded += device to urgency }
    }
}

/** Push gateway that records each wake handed to it and forwards nothing. */
internal class RecordingPushGatewayService : PushGatewayService {
    private val lock = SynchronizedObject()
    private val recorded = mutableListOf<Pair<PeerId, SystemPayload.PushWake>>()

    /** Every `(source, wake)` handed to [onPushWake], in order. */
    val wakes: List<Pair<PeerId, SystemPayload.PushWake>> get() = synchronized(lock) { recorded.toList() }

    override suspend fun onPushWake(source: PeerId, wake: SystemPayload.PushWake) {
        synchronized(lock) { recorded += source to wake }
    }
}

/** This device's push gateway as the orchestrator sees it: [stats] are set by the test, reloads are counted. */
internal class RecordingLocalPushGateway : LocalPushGateway {
    val statsFlow = MutableStateFlow(PushGatewayStats())

    /** How often [reloadCredentials] was called. */
    var reloads: Int = 0
        private set

    override val stats: StateFlow<PushGatewayStats> = statsFlow

    override suspend fun reloadCredentials() {
        reloads++
    }
}

/** One FCM wake as [RecordingFcmClient] received it. */
internal data class FcmWake(
    val account: FcmServiceAccount,
    val target: PushTarget.Fcm,
    val urgency: PushWakeUrgency,
    val ttl: Duration,
)

/** FCM sender that records each wake and answers what [answer] returns (accepted by default). */
internal class RecordingFcmClient(
    var answer: suspend (FcmWake) -> PushSendResult = { PushSendResult.Delivered },
) : FcmClient {
    private val lock = SynchronizedObject()
    private val recorded = mutableListOf<FcmWake>()

    /** Every wake sent, in order, recorded before [answer] runs. */
    val wakes: List<FcmWake> get() = synchronized(lock) { recorded.toList() }

    override suspend fun sendWake(
        account: FcmServiceAccount,
        target: PushTarget.Fcm,
        urgency: PushWakeUrgency,
        ttl: Duration,
    ): PushSendResult {
        val wake = FcmWake(account, target, urgency, ttl)
        synchronized(lock) { recorded += wake }
        return answer(wake)
    }
}

/** One WebPush wake as [RecordingWebPushClient] received it. */
internal class WebPushWake(
    val target: PushTarget.UnifiedPush,
    val urgency: PushWakeUrgency,
    val ttl: Duration,
    val vapid: VapidKeyPair?,
)

/** WebPush sender that records each wake and answers what [answer] returns (accepted by default). */
internal class RecordingWebPushClient(
    var answer: suspend (WebPushWake) -> PushSendResult = { PushSendResult.Delivered },
) : WebPushClient {
    private val lock = SynchronizedObject()
    private val recorded = mutableListOf<WebPushWake>()

    /** Every wake sent, in order, recorded before [answer] runs. */
    val wakes: List<WebPushWake> get() = synchronized(lock) { recorded.toList() }

    override suspend fun sendWake(
        target: PushTarget.UnifiedPush,
        urgency: PushWakeUrgency,
        ttl: Duration,
        vapid: VapidKeyPair?,
    ): PushSendResult {
        val wake = WebPushWake(target, urgency, ttl, vapid)
        synchronized(lock) { recorded += wake }
        return answer(wake)
    }
}

/** The push gateway's keyring slots as the test sets them; an empty slot reads null. Counts the reads. */
internal class FakePushGatewayCredentials(
    var fcmSlot: ByteArray? = null,
    var vapidSlot: ByteArray? = null,
) : PushGatewayCredentialsProvider {
    var fcmReads = 0
        private set
    var vapidReads = 0
        private set

    override suspend fun fcmServiceAccountJson(): ByteArray? {
        fcmReads++
        return fcmSlot
    }

    override suspend fun vapidPrivateKey(): ByteArray? {
        vapidReads++
        return vapidSlot
    }
}
