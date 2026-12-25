@file:OptIn(InternalCoroutinesApi::class)

package org.yapyap.testfixtures

import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.routing.push.PushGatewayService
import org.yapyap.routing.push.PushWakes
import org.yapyap.routing.push.WakeAnswer
import org.yapyap.routing.push.port.PushGatewayCredentialsProvider
import org.yapyap.routing.router.Push
import org.yapyap.routing.router.PushGatewayStats
import org.yapyap.transport.push.FcmClient
import org.yapyap.transport.push.FcmServiceAccount
import org.yapyap.transport.push.PushSendResult
import org.yapyap.transport.push.WebPushClient
import kotlin.time.Duration
import kotlin.time.Instant

/** Push wakes that record what was asked for and wake nobody. */
internal class RecordingPushWakes : PushWakes {
    private val lock = SynchronizedObject()
    private val recorded = mutableListOf<String>()

    /** Every call, in order, as `what device…`. */
    val calls: List<String> get() = synchronized(lock) { recorded.toList() }

    private fun record(call: String) {
        synchronized(lock) { recorded += call }
    }

    override fun callRinging(devices: Collection<PeerId>, duration: Duration) = record("ringing ${devices.joinToString { it.id }}")
    override fun callEnded(devices: Collection<PeerId>) = record("ended ${devices.joinToString { it.id }}")
    override fun messageDeferred(device: PeerId, messageId: MessageId) = record("deferred ${device.id}")

    override fun messageConfirmed(device: PeerId, messageId: MessageId) = record("confirmed ${device.id}")
}

/** Push provider that serves the phones in [served] and answers each request with [answer]. */
internal class FakePushGatewayService(
    var served: Set<PeerId> = emptySet(),
    var answer: suspend () -> WakeAnswer = { WakeAnswer.ACCEPTED },
) : PushGatewayService {
    private val lock = SynchronizedObject()
    private val recorded = mutableListOf<Pair<PeerId, PeerId>>()

    /** Every `(source, phone)` asked for, in order. */
    val forwarded: List<Pair<PeerId, PeerId>> get() = synchronized(lock) { recorded.toList() }

    override val stats: StateFlow<PushGatewayStats> = MutableStateFlow(PushGatewayStats())

    override suspend fun serves(phone: PeerId): Boolean = phone in served

    override suspend fun forward(source: PeerId, phone: PeerId, until: Instant): WakeAnswer {
        synchronized(lock) { recorded += source to phone }
        return answer()
    }
}

/** Push as the orchestrator uses it: the state is set by the test, and what it wakes phones for is recorded. */
internal class FakePush : Push {
    override val gatewayStats = MutableStateFlow(PushGatewayStats())
    override val unwakeableAccounts = MutableStateFlow<Set<AccountId>>(emptySet())

    /** The messages of each [wakePhones] call. */
    val woken = mutableListOf<Set<MessageId>>()

    override fun wakePhones(messages: Collection<MessageId>) {
        woken += messages.toSet()
    }
}

/** One FCM wake as [RecordingFcmClient] received it. */
internal data class FcmWake(
    val account: FcmServiceAccount,
    val target: PushTarget.Fcm,
    val ttl: Duration,
)

/** FCM sender that records each wake and answers what [answer] returns (accepted by default). */
internal class RecordingFcmClient(
    var answer: suspend (FcmWake) -> PushSendResult = { PushSendResult.Delivered },
    /** What Google says about a key's access. */
    var access: PushSendResult = PushSendResult.Delivered,
) : FcmClient {
    private val lock = SynchronizedObject()
    private val recorded = mutableListOf<FcmWake>()

    /** Every wake sent, in order, recorded before [answer] runs. */
    val wakes: List<FcmWake> get() = synchronized(lock) { recorded.toList() }

    override suspend fun sendWake(
        account: FcmServiceAccount,
        target: PushTarget.Fcm,
        ttl: Duration,
    ): PushSendResult {
        val wake = FcmWake(account, target, ttl)
        synchronized(lock) { recorded += wake }
        return answer(wake)
    }

    override suspend fun checkAccess(account: FcmServiceAccount, projectId: String): PushSendResult = access
}

/** One WebPush wake as [RecordingWebPushClient] received it. */
internal class WebPushWake(
    val target: PushTarget.UnifiedPush,
    val ttl: Duration,
)

/** WebPush sender that records each wake and alert, and answers what [answer] returns and [alertAnswer] (accepted by default). */
internal class RecordingWebPushClient(
    var answer: suspend (WebPushWake) -> PushSendResult = { PushSendResult.Delivered },
) : WebPushClient {
    private val lock = SynchronizedObject()
    private val recorded = mutableListOf<WebPushWake>()

    private val recordedAlerts = mutableListOf<PushTarget.Alert>()

    var alertAnswer: PushSendResult = PushSendResult.Delivered

    /** Every alert sent, in order. */
    val alerts: List<PushTarget.Alert> get() = synchronized(lock) { recordedAlerts.toList() }

    /** Every wake sent, in order, recorded before [answer] runs. */
    val wakes: List<WebPushWake> get() = synchronized(lock) { recorded.toList() }

    override suspend fun sendWake(
        target: PushTarget.UnifiedPush,
        ttl: Duration,
    ): PushSendResult {
        val wake = WebPushWake(target, ttl)
        synchronized(lock) { recorded += wake }
        return answer(wake)
    }

    override suspend fun sendAlert(target: PushTarget.Alert): PushSendResult {
        synchronized(lock) { recordedAlerts += target }
        return alertAnswer
    }
}

/** The push gateway's key as the test sets it; null is none. */
internal class FakePushGatewayCredentials(var fcmKey: String? = null) : PushGatewayCredentialsProvider {
    override suspend fun fcmServiceAccount(): FcmServiceAccount? = fcmKey?.let { FcmServiceAccount.parse(it) }
}
