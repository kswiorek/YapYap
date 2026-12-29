package org.yapyap.routing.presence

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.ShownStatus
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.link.LinkedStateTeller
import org.yapyap.routing.link.LinkedStates
import org.yapyap.routing.outbound.SystemSender
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.DeviceRole
import org.yapyap.routing.router.RouterService
import org.yapyap.routing.router.RoutingContext
import kotlin.time.Instant

/**
 * The status devices of different accounts tell each other for their users to see (docs/modules/shown-status.md §4,
 * §5), over one SYSTEM packet to linked devices. It says nothing about who can be reached, which is
 * [PeerAvailabilityRegistry]'s, and nothing that sends goes by it.
 */
internal class ShownStatusService(
    private val ctx: RoutingContext,
    systemSender: SystemSender,
) : ShownStatusInbound, RouterService {
    /** A device's [status]; [loggedOffAt], by this device's clock, once it has logged off. */
    private data class Word(val status: ShownStatus, val loggedOffAt: Instant? = null)

    /** What this device says; null until it has something to say, which a relay never has. */
    private val own = MutableStateFlow<SystemPayload.ShownStatusState?>(null)

    private val teller = LinkedStateTeller(
        ctx, own, ::devicesOfOthers, LogEvent.SHOWN_STATUS_SENT, systemSender::sendShownStatus,
    )

    private val said = MutableStateFlow<Map<PeerId, Word>>(emptyMap())

    private val heard = LinkedStates<Word>(
        ctx,
        fades = { listOf(LinkedStates.Fade(ctx.routerConfig.value.statusLinkGrace) { null }) },
        onChange = { said.value = it },
    )

    /** What every other account shows: the best of its devices, without relays. One that isn't in it is offline. */
    val accountStatuses: Flow<Map<AccountId, ShownStatus>> = said.map(::byAccount).distinctUntilChanged()

    /** Says [status] of this device to the devices of all other accounts, those linked later included. */
    fun show(status: ShownStatus) {
        own.value = SystemPayload.ShownStatusState(status)
    }

    override suspend fun onShownStatus(source: PeerId, status: ShownStatus, sentAt: Instant) =
        heard.hear(source, sentAt) { Word(status) }

    override suspend fun onLogOff(source: PeerId, sentAt: Instant) =
        heard.hear(source, sentAt) { Word(ShownStatus.OFFLINE, loggedOffAt = ctx.clock.now()) }

    override fun runIn(scope: CoroutineScope): List<Job> = heard.runIn(scope) + teller.runIn(scope) +
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                ctx.peerLinks.linkUps.collect { up ->
                    val since = ctx.clock.now()
                    launch { assumeOnline(up.peer, since) }
                }
            }

    /** Says nothing more to other devices; called before this device logs off. */
    fun stopTelling() = teller.stop()

    /** A device that stays silent, linked [since], is of a version that has no status, and counts as online. */
    private suspend fun assumeOnline(device: PeerId, since: Instant) {
        delay(ctx.routerConfig.value.statusSilenceWait)
        heard.assume(device) { last ->
            val leftBefore = last?.loggedOffAt?.let { it < since }
            if (last == null || leftBefore == true) Word(ShownStatus.ONLINE) else null
        }
    }

    private suspend fun byAccount(words: Map<PeerId, Word>): Map<AccountId, ShownStatus> {
        val own = ctx.localIdentity.getLocalAccountId()
        return words
            // A person's devices only: an always-on relay would make its owner look online.
            .filterKeys { ctx.devices.getDeviceRole(it) == DeviceRole.USER }
            .mapNotNull { (device, word) -> ctx.devices.getAccountIdForDevice(device)?.let { it to word.status } }
            .filter { (account, _) -> account != own }
            .groupingBy { (account, _) -> account }
            .fold(ShownStatus.OFFLINE) { best, (_, status) -> minOf(best, status) }
    }

    private suspend fun devicesOfOthers(): List<PeerId> {
        val own = ctx.devices.getAllPeerDevicesForAccount(ctx.localIdentity.getLocalAccountId(), Audience.USERS).toSet()
        return ctx.devices.getAllActiveDeviceIds(Audience.USERS).filter { it != ctx.localDeviceId && it !in own }
    }
}
