package org.yapyap.routing.push

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.link.StaleLookups
import org.yapyap.routing.outbound.EnvelopeDispatcher
import org.yapyap.routing.outbound.OutboxProcessor
import org.yapyap.routing.policy.LinkPreferencePolicy
import org.yapyap.routing.policy.NoRelaySelection
import org.yapyap.routing.presence.FakePeerAvailabilityStore
import org.yapyap.routing.presence.PeerAvailabilityRegistry
import org.yapyap.routing.router.OutboxOutcome
import org.yapyap.routing.router.TrackingPacketOutbox
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.PushWakeMark
import org.yapyap.routing.store.RelayBackup
import org.yapyap.testfixtures.FakePushGatewayService
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * The sender's side of push over the real outbox and candidate loop: when a phone is woken, through which provider,
 * and until when (docs/modules/mobile/push-notifications.md §1.2 and §1.3). Time is the test scheduler's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DefaultPushWakesTest {

    private class Rig(scope: TestScope, val outbox: TrackingPacketOutbox = TrackingPacketOutbox(), linked: List<PeerId>) {
        val clock = object : Clock {
            override fun now(): Instant = epochSeconds(10_000L) + scope.testScheduler.currentTime.milliseconds
        }
        val world = PushTestWorld(time = clock)
        val config get() = world.config
        val scores = FakePeerAvailabilityStore()
        val availability = PeerAvailabilityRegistry(clock, world.ctx.routerConfig, scores)
        val ownGateway = FakePushGatewayService()
        private val torLinks = LinkKeeper(
            name = "Tor-test",
            sessions = world.ctx.torPeers,
            targets = { emptyList() },
            ready = flowOf(false),
            config = MutableStateFlow(config.torLinkKeeperConfig),
            clock = clock,
        )
        val processor = OutboxProcessor(
            ctx = world.ctx,
            dispatcher = EnvelopeDispatcher(world.ctx),
            transportPolicy = LinkPreferencePolicy(world.ctx.routerConfig),
            packetOutbox = outbox,
            maxIdlePoll = MutableStateFlow(60.seconds),
            peerAvailabilityRegistry = availability,
            linkKeeper = torLinks,
            staleLookups = StaleLookups(world.ctx, availability),
            relaySelection = NoRelaySelection,
        )
        val wakes = DefaultPushWakes(
            ctx = world.ctx,
            outbox = processor,
            rows = outbox,
            ownGateway = ownGateway,
            availability = availability,
            linkKeeper = torLinks,
            maxIdlePoll = MutableStateFlow(60.seconds),
        )

        init {
            // Links are only what [linked] and the test open.
            world.tor.unlinkedEndpoints += OTHER_GATEWAY_ENDPOINT
            world.identity.pushTargets[PHONE_DEVICE] = PushTarget.Fcm(PROJECT, "token")
            world.identity.deviceTypes[PHONE_DEVICE] = DeviceType.ANDROID
            world.identity.deviceTypes[DESKTOP_DEVICE] = DeviceType.DESKTOP
            world.identity.deviceTypes[RELAY_DEVICE] = DeviceType.HEADLESS
            world.identity.fcmProviders[PROJECT] = listOf(PROVIDER_A, PROVIDER_B)
            linked.forEach(world::openLink)
            processor.runIn(scope.backgroundScope)
            scope.backgroundScope.launch {
                processor.outcomes.collect { outcome ->
                    when (val tag = outcome.tag) {
                        OutboxTag.PushWake -> wakes.offerOutcome(outcome)
                        is OutboxTag.Message ->
                            if (outcome is OutboxOutcome.Acked) wakes.messageConfirmed(outcome.target, tag.messageId)

                        else -> Unit
                    }
                }
            }
            wakes.runIn(scope.backgroundScope)
        }

        /** Queues [message] for [device] as the messenger does, wanting a wake when it has a push target. */
        suspend fun queue(device: PeerId, message: MessageId = MessageId(Uuid.random()), lifetime: Duration = 48.hours): BinaryEnvelope {
            val envelope = world.ctx.envelope(
                packetType = PacketType.MESSAGE,
                target = device,
                routingHeader = byteArrayOf(1),
                expiresAt = clock.now() + lifetime,
                dispositionRequested = true,
            )
            val wanted = world.identity.pushTargets[device] != null
            processor.enqueueAndWake(
                envelope,
                nextRetryAt = clock.now(),
                relayBackup = RelayBackup.PENDING,
                pushWake = if (wanted) PushWakeMark.WANTED else PushWakeMark.NONE,
                tag = OutboxTag.Message(message),
            )
            return envelope
        }

        suspend fun ack(envelope: BinaryEnvelope) = processor.onDisposition(envelope.packetId)

        /** The requests to providers sent so far, oldest first. */
        val asked: List<BinaryEnvelope>
            get() = world.webRtc.sendEnvelopeCalls.map { it.second }
                .filter { it.packetType == PacketType.SYSTEM }
                .filter { SystemPayload.decode(it.routingHeader) is SystemPayload.PushWake }
                .distinctBy { it.packetId }

        val providersAsked: List<PeerId> get() = asked.map { it.target }

        suspend fun answer(reason: PacketNackReason? = null) = processor.onDisposition(asked.last().packetId, reason)

        /** The phone woke up and linked. */
        suspend fun phoneArrives() {
            availability.markReachable(PHONE_DEVICE, clock.now())
            world.openLink(PHONE_DEVICE)
        }
    }

    private fun TestScope.rig(
        vararg linked: PeerId = arrayOf(PROVIDER_A, PROVIDER_B),
        outbox: TrackingPacketOutbox = TrackingPacketOutbox(),
    ): Rig = Rig(this, outbox, linked.toList()).also { runCurrent() }

    @Test
    fun message_phoneWithoutALink_asksOneProviderToWakeIt() = runTest {
        val r = rig()

        r.queue(PHONE_DEVICE)
        runCurrent()

        val request = r.asked.single()
        assertEquals(PROVIDER_A, request.target)
        assertEquals(SystemPayload.PushWake(PHONE_DEVICE), SystemPayload.decode(request.routingHeader))
        assertTrue(request.dispositionRequested)
    }

    @Test
    fun handedOver_ownPhoneWithoutALink_isWokenOnceForAllOfThem() = runTest {
        val r = rig()
        r.world.identity.pushTargets[OWN_PHONE_DEVICE] = PushTarget.Fcm(PROJECT, "own-token")

        r.wakes.wakePhones(List(3) { MessageId(Uuid.random()) })
        runCurrent()

        val request = r.asked.single()
        assertEquals(SystemPayload.PushWake(OWN_PHONE_DEVICE), SystemPayload.decode(request.routingHeader))
    }

    @Test
    fun handedOver_ownPhoneIsAwake_wakesNobody() = runTest {
        val r = rig(PROVIDER_A, OWN_PHONE_DEVICE)
        r.world.identity.pushTargets[OWN_PHONE_DEVICE] = PushTarget.Fcm(PROJECT, "own-token")
        r.availability.markReachable(OWN_PHONE_DEVICE, r.clock.now())

        r.wakes.wakePhones(listOf(MessageId(Uuid.random())))
        advanceTimeBy(5.minutes)

        assertTrue(r.asked.isEmpty())
    }

    @Test
    fun unwakeableAccounts_providersAwayForAShortWhile_namesNobody() = runTest {
        val r = rig(linked = emptyArray())
        r.queue(PHONE_DEVICE)
        advanceTimeBy(r.config.unwakeableAfter - 1.milliseconds)
        assertTrue(r.wakes.unwakeableAccounts.value.isEmpty())

        r.world.openLink(PROVIDER_A)
        runCurrent()
        r.answer()
        advanceTimeBy(5.minutes)

        assertTrue(r.wakes.unwakeableAccounts.value.isEmpty())
    }

    @Test
    fun unwakeableAccounts_noProviderLinked_namesTheAccount_untilOneLinks() = runTest {
        val r = rig(linked = emptyArray())
        r.queue(PHONE_DEVICE)
        advanceTimeBy(r.config.unwakeableAfter + 1.milliseconds)
        assertEquals(setOf(PHONE_ACCOUNT), r.wakes.unwakeableAccounts.value)

        r.world.openLink(PROVIDER_A)
        runCurrent()

        assertEquals(PROVIDER_A, r.asked.single().target)
        r.answer()
        runCurrent()
        assertTrue(r.wakes.unwakeableAccounts.value.isEmpty())
    }

    @Test
    fun unwakeableAccounts_anotherMessageToTheSamePhone_changesNothing() = runTest {
        val r = rig(PROVIDER_A)
        val seen = mutableListOf<Set<AccountId>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { r.wakes.unwakeableAccounts.collect { seen += it } }
        repeat(2) {
            r.queue(PHONE_DEVICE)
            runCurrent()
            r.answer(PacketNackReason.DECLINED)
            advanceTimeBy(r.config.unwakeableAfter + 1.milliseconds)
        }
        assertEquals(listOf(emptySet(), setOf(PHONE_ACCOUNT)), seen)
    }

    @Test
    fun unwakeableAccounts_messageExpires_theAccountLeaves() = runTest {
        val r = rig(linked = emptyArray())
        r.queue(PHONE_DEVICE, lifetime = 2.minutes)
        advanceTimeBy(r.config.unwakeableAfter + 1.milliseconds)
        assertEquals(setOf(PHONE_ACCOUNT), r.wakes.unwakeableAccounts.value)
        advanceTimeBy(2.minutes + r.config.unwakeableRecheck)
        assertTrue(r.wakes.unwakeableAccounts.value.isEmpty())
    }

    @Test
    fun unwakeableAccounts_aLinkedDeviceBecomesAProvider_theAccountLeaves() = runTest {
        val r = rig(PROVIDER_A)
        r.world.identity.fcmProviders[PROJECT] = listOf(PROVIDER_B)
        r.queue(PHONE_DEVICE)
        advanceTimeBy(r.config.unwakeableAfter + 1.milliseconds)
        assertEquals(setOf(PHONE_ACCOUNT), r.wakes.unwakeableAccounts.value)
        r.world.identity.fcmProviders[PROJECT] = listOf(PROVIDER_A, PROVIDER_B)
        advanceTimeBy(r.config.unwakeableRecheck + 1.seconds)
        assertTrue(r.wakes.unwakeableAccounts.value.isEmpty())
    }

    @Test
    fun unwakeableAccounts_everyLinkedProviderDeclines_namesTheAccount() = runTest {
        val r = rig(PROVIDER_A)
        r.queue(PHONE_DEVICE)
        runCurrent()
        assertTrue(r.wakes.unwakeableAccounts.value.isEmpty())
        r.answer(PacketNackReason.DECLINED)
        advanceTimeBy(r.config.unwakeableAfter + 1.milliseconds)
        assertEquals(setOf(PHONE_ACCOUNT), r.wakes.unwakeableAccounts.value)
    }

    @Test
    fun unwakeableAccounts_pushTakenButThePhoneStaysAway_doesNotNameTheAccount() = runTest {
        val r = rig(PROVIDER_A)
        r.queue(PHONE_DEVICE)
        runCurrent()
        r.answer()
        advanceTimeBy(r.config.pushWakeMessageArrivalWait + 5.minutes)
        assertTrue(r.wakes.unwakeableAccounts.value.isEmpty())
    }

    @Test
    fun unwakeableAccounts_theDesktopConfirmsAfterAll_nobodyIsNamed() = runTest {
        val r = rig(linked = emptyArray())
        val message = MessageId(Uuid.random())
        r.queue(PHONE_DEVICE, message)
        advanceTimeBy(r.config.unwakeableAfter + 1.milliseconds)
        assertEquals(setOf(PHONE_ACCOUNT), r.wakes.unwakeableAccounts.value)

        r.wakes.messageConfirmed(DESKTOP_DEVICE, message)
        runCurrent()

        assertTrue(r.wakes.unwakeableAccounts.value.isEmpty())
    }

    @Test
    fun unwakeableAccounts_anotherPhoneOfTheAccountNeedsNoWake_doesNotNameTheAccount() = runTest {
        val r = rig(linked = emptyArray())
        r.world.identity.pushTargets[SECOND_PHONE_DEVICE] = PushTarget.Fcm(PROJECT, "second")
        r.queue(PHONE_DEVICE)
        advanceTimeBy(r.config.unwakeableAfter + 1.milliseconds)
        assertTrue(r.wakes.unwakeableAccounts.value.isEmpty())
    }

    @Test
    fun unwakeableAccounts_aCallOnly_namesNobody() = runTest {
        val r = rig(linked = emptyArray())
        r.wakes.callRinging(listOf(PHONE_DEVICE), RINGING)
        runCurrent()
        assertTrue(r.wakes.unwakeableAccounts.value.isEmpty())
    }

    @Test
    fun handOverToProviders_waitsForTheProvidersAnswer_notForThePhone() = runTest {
        val r = rig()
        r.world.identity.pushTargets[OWN_PHONE_DEVICE] = PushTarget.Fcm(PROJECT, "own-token")
        r.wakes.wakePhones(listOf(MessageId(Uuid.random())))

        val waiting = backgroundScope.launch { r.wakes.handOverToProviders() }
        runCurrent()
        assertTrue(waiting.isActive)
        r.answer()
        runCurrent()

        assertFalse(waiting.isActive)
    }

    @Test
    fun handOverToProviders_afterAWakeThatCouldNotBeHandled_doesNotWaitForIt() = runTest {
        val r = rig()
        r.world.identity.pushTargets[OWN_PHONE_DEVICE] = PushTarget.Fcm(PROJECT, "own-token")
        r.wakes.wakePhones(object : AbstractCollection<MessageId>() {
            override val size = 1
            override fun iterator(): Iterator<MessageId> = error("unreadable")
        })

        val waiting = backgroundScope.launch { r.wakes.handOverToProviders() }
        runCurrent()

        assertFalse(waiting.isActive)
    }

    @Test
    fun handOverToProviders_noProviderLinked_doesNotWait() = runTest {
        val r = rig(linked = emptyArray())
        r.world.identity.pushTargets[OWN_PHONE_DEVICE] = PushTarget.Fcm(PROJECT, "own-token")
        r.wakes.wakePhones(listOf(MessageId(Uuid.random())))

        val waiting = backgroundScope.launch { r.wakes.handOverToProviders() }
        runCurrent()

        assertFalse(waiting.isActive)
    }

    @Test
    fun handOverToProviders_linkedDesktopStillSilent_wakesThePhoneWithoutTheUsualWait() = runTest {
        val r = rig(PROVIDER_A, DESKTOP_DEVICE)
        val message = MessageId(Uuid.random())
        r.queue(PHONE_DEVICE, message)
        r.queue(DESKTOP_DEVICE, message)
        runCurrent()
        assertTrue(r.asked.isEmpty(), "the desktop has time to confirm")

        val waiting = backgroundScope.launch { r.wakes.handOverToProviders() }
        runCurrent()
        assertEquals(listOf(PROVIDER_A), r.providersAsked)
        assertTrue(waiting.isActive)
        r.answer()
        runCurrent()

        assertFalse(waiting.isActive)
    }

    @Test
    fun handOverToProviders_linkedDesktopConfirmed_wakesNobody() = runTest {
        val r = rig(PROVIDER_A, DESKTOP_DEVICE)
        val message = MessageId(Uuid.random())
        r.queue(PHONE_DEVICE, message)
        val toDesktop = r.queue(DESKTOP_DEVICE, message)
        runCurrent()
        r.ack(toDesktop)
        runCurrent()

        val waiting = backgroundScope.launch { r.wakes.handOverToProviders() }
        runCurrent()

        assertFalse(waiting.isActive)
        assertTrue(r.asked.isEmpty())
    }

    @Test
    fun message_phoneSaidGoodbyeButItsLinkLooksOpen_wakesIt() = runTest {
        val r = rig()
        r.phoneArrives()
        runCurrent()
        r.availability.markOffline(PHONE_DEVICE)

        r.wakes.messageDeferred(PHONE_DEVICE, MessageId(Uuid.random()))
        runCurrent()

        assertEquals(listOf(PROVIDER_A), r.providersAsked)
    }

    @Test
    fun message_twoToOnePhone_areOneWake() = runTest {
        val r = rig()

        r.queue(PHONE_DEVICE)
        r.queue(PHONE_DEVICE)
        runCurrent()

        assertEquals(1, r.asked.size)
    }

    @Test
    fun message_deviceWithoutAPushTarget_wakesNobody() = runTest {
        val r = rig()

        r.queue(SECOND_PHONE_DEVICE)
        advanceTimeBy(5.minutes)

        assertTrue(r.asked.isEmpty())
    }

    @Test
    fun message_overADeadLink_wakesThePhoneOnceNoAckComes() = runTest {
        val r = rig(PROVIDER_A, PHONE_DEVICE)

        r.queue(PHONE_DEVICE)
        advanceTimeBy(5.seconds)
        assertTrue(r.asked.isEmpty(), "the link looks open")
        advanceTimeBy(r.config.relayBackupAfter)

        assertEquals(listOf(PROVIDER_A), r.providersAsked)
    }

    @Test
    fun message_deliveredOverTheLink_wakesNobody() = runTest {
        val r = rig(PROVIDER_A, PHONE_DEVICE)

        val sent = r.queue(PHONE_DEVICE)
        runCurrent()
        r.ack(sent)
        advanceTimeBy(5.minutes)

        assertTrue(r.asked.isEmpty())
    }

    @Test
    fun message_linkedDesktopConfirms_leavesThePhoneAsleep() = runTest {
        val r = rig(PROVIDER_A, DESKTOP_DEVICE)
        val message = MessageId(Uuid.random())

        val toPhone = r.queue(PHONE_DEVICE, message)
        val toDesktop = r.queue(DESKTOP_DEVICE, message)
        advanceTimeBy(2.seconds)
        r.ack(toDesktop)
        advanceTimeBy(10.minutes)

        assertTrue(r.asked.isEmpty())
        assertEquals(PushWakeMark.NONE, r.outbox.pushWakeOf(toPhone.packetId))
    }

    @Test
    fun message_linkedDesktopStaysSilent_wakesThePhoneAfterTheWait() = runTest {
        val r = rig(PROVIDER_A, DESKTOP_DEVICE)
        val message = MessageId(Uuid.random())

        r.queue(PHONE_DEVICE, message)
        r.queue(DESKTOP_DEVICE, message)
        advanceTimeBy(r.config.pushDesktopAckWait - 1.milliseconds)
        assertTrue(r.asked.isEmpty())
        advanceTimeBy(2.milliseconds)

        assertEquals(listOf(PROVIDER_A), r.providersAsked)
    }

    @Test
    fun message_headlessDeviceOrOtherPhoneConfirms_stillWakesThePhone() = runTest {
        val r = rig(PROVIDER_A, RELAY_DEVICE, THIRD_PHONE_DEVICE)
        r.world.identity.deviceTypes[THIRD_PHONE_DEVICE] = DeviceType.ANDROID
        val message = MessageId(Uuid.random())

        val toPhone = r.queue(PHONE_DEVICE, message)
        val toRelay = r.queue(RELAY_DEVICE, message)
        val toOtherPhone = r.queue(THIRD_PHONE_DEVICE, message)
        r.ack(toRelay)
        r.ack(toOtherPhone)
        runCurrent()

        assertEquals(listOf(PROVIDER_A), r.providersAsked)
        assertEquals(PushWakeMark.OWED, r.outbox.pushWakeOf(toPhone.packetId))
    }

    @Test
    fun provider_declines_theNextIsAskedAtOnce_andItIsNotAskedAgain() = runTest {
        val r = rig()
        r.queue(PHONE_DEVICE)
        runCurrent()

        r.answer(PacketNackReason.DECLINED)
        runCurrent()
        assertEquals(listOf(PROVIDER_A, PROVIDER_B), r.providersAsked)
        r.answer(PacketNackReason.DECLINED)
        advanceTimeBy(30.minutes)

        assertEquals(listOf(PROVIDER_A, PROVIDER_B), r.providersAsked)
    }

    @Test
    fun provider_unavailable_theNextIsAskedAtOnce_andItMayBeAskedAgain() = runTest {
        val r = rig()
        r.queue(PHONE_DEVICE)
        runCurrent()

        r.answer(PacketNackReason.UNAVAILABLE)
        runCurrent()
        assertEquals(listOf(PROVIDER_A, PROVIDER_B), r.providersAsked)
        r.answer(PacketNackReason.UNAVAILABLE)
        advanceTimeBy(5.minutes)

        assertTrue(r.providersAsked.size > 2, "asked again later: ${r.providersAsked}")
    }

    @Test
    fun provider_unavailableWhileTheOtherHasNoLink_isAskedAgainAfterTheBackoffOnly() = runTest {
        val r = rig(PROVIDER_A)
        r.queue(PHONE_DEVICE)
        runCurrent()

        r.answer(PacketNackReason.UNAVAILABLE)
        advanceTimeBy(r.config.candidateRetryDelay - 1.seconds)
        assertEquals(1, r.asked.size)
        advanceTimeBy(2.seconds)

        assertEquals(listOf(PROVIDER_A, PROVIDER_A), r.providersAsked)
    }

    @Test
    fun provider_answersAfterThePhoneArrived_doesNotCountForTheNextWake() = runTest {
        val r = rig()
        r.queue(PHONE_DEVICE)
        runCurrent()
        r.phoneArrives()
        advanceTimeBy(r.config.pushWakeMessageAttemptTimeout + 1.seconds)

        r.wakes.messageDeferred(PHONE_DEVICE, MessageId(Uuid.random()))
        runCurrent()

        assertEquals(listOf(PROVIDER_A, PROVIDER_A), r.providersAsked)
    }

    @Test
    fun phoneArrivesWhileTheProviderIsAsked_aWakeFiledRightAfter_asksAtOnce() = runTest {
        val r = rig(PROVIDER_A)
        r.queue(PHONE_DEVICE)
        runCurrent()
        r.phoneArrives()
        runCurrent()
        r.world.closeLink(PHONE_DEVICE)
        advanceTimeBy(1.milliseconds)

        r.wakes.messageDeferred(PHONE_DEVICE, MessageId(Uuid.random()))
        runCurrent()

        assertEquals(listOf(PROVIDER_A, PROVIDER_A), r.providersAsked)
    }

    @Test
    fun messageWhileThePhoneMayArrive_isTheSameWake_andThePushStillCountsAsWithoutResult() = runTest {
        val r = rig(PROVIDER_A)
        r.queue(PHONE_DEVICE)
        runCurrent()
        r.answer()
        advanceTimeBy(1.seconds)

        r.queue(PHONE_DEVICE)
        advanceTimeBy(r.config.pushWakeMessageArrivalWait)
        assertEquals(2, r.asked.size, "the first push and its repeat")
        r.answer()
        advanceTimeBy(60.minutes)

        assertEquals(2, r.asked.size)
    }

    @Test
    fun ownGateway_andTheOthersFail_isTriedFirstAgain() = runTest {
        val r = rig(PROVIDER_A)
        r.ownGateway.served = setOf(PHONE_DEVICE)
        r.ownGateway.answer = { WakeAnswer.UNAVAILABLE }
        r.queue(PHONE_DEVICE)
        runCurrent()
        r.answer(PacketNackReason.UNAVAILABLE)

        advanceTimeBy(r.config.candidateRetryDelayAfter(1) + 1.seconds)

        assertEquals(2, r.ownGateway.forwarded.size)
    }

    @Test
    fun provider_staysSilent_theNextIsAskedWhenTheRequestExpires() = runTest {
        val r = rig()
        r.queue(PHONE_DEVICE)
        runCurrent()

        advanceTimeBy(r.config.pushWakeMessageAttemptTimeout - 1.milliseconds)
        assertEquals(1, r.asked.size)
        advanceTimeBy(100.milliseconds)

        assertEquals(listOf(PROVIDER_A, PROVIDER_B), r.providersAsked)
    }

    @Test
    fun provider_acceptsButThePhoneStaysAway_theNextIsAskedAfterTheArrivalWait() = runTest {
        val r = rig()
        r.queue(PHONE_DEVICE)
        runCurrent()

        r.answer()
        advanceTimeBy(r.config.pushWakeMessageArrivalWait - 1.milliseconds)
        assertEquals(1, r.asked.size)
        advanceTimeBy(10.milliseconds)

        assertEquals(listOf(PROVIDER_A, PROVIDER_B), r.providersAsked)
    }

    @Test
    fun onlyProvider_acceptsButThePhoneStaysAway_pushesOnceMore_untilAnotherMessage() = runTest {
        val r = rig(PROVIDER_A)
        r.queue(PHONE_DEVICE)
        runCurrent()

        r.answer()
        advanceTimeBy(r.config.pushWakeMessageArrivalWait - 1.milliseconds)
        assertEquals(1, r.asked.size)
        advanceTimeBy(10.milliseconds)
        assertEquals(2, r.asked.size)
        assertTrue(r.wakes.busy.first())
        r.answer()
        advanceTimeBy(90.minutes)
        assertEquals(2, r.asked.size)
        assertFalse(r.wakes.busy.first())

        r.queue(PHONE_DEVICE)
        runCurrent()
        assertEquals(3, r.asked.size)
    }

    @Test
    fun onlyProvider_phoneArrivesAfterThePush_isNotAskedAgain() = runTest {
        val r = rig(PROVIDER_A)
        val sent = r.queue(PHONE_DEVICE)
        runCurrent()
        r.answer()
        advanceTimeBy(5.seconds)

        r.phoneArrives()
        r.ack(sent)
        advanceTimeBy(5.minutes)

        assertEquals(1, r.asked.size)
    }

    @Test
    fun provider_withoutResult_pushesAgainOnceTheOtherDeclines() = runTest {
        val r = rig()
        r.queue(PHONE_DEVICE)
        runCurrent()
        r.answer()
        advanceTimeBy(r.config.pushWakeMessageArrivalWait + 1.seconds)

        r.answer(PacketNackReason.DECLINED)
        runCurrent()

        assertEquals(listOf(PROVIDER_A, PROVIDER_B, PROVIDER_A), r.providersAsked)
    }

    @Test
    fun phoneThatIsOff_everyProviderIsAskedOnce_untilAnotherMessage() = runTest {
        val r = rig()
        r.queue(PHONE_DEVICE)
        repeat(2) {
            runCurrent()
            r.answer()
            advanceTimeBy(r.config.pushWakeMessageArrivalWait + 1.seconds)
        }
        advanceTimeBy(90.minutes)
        assertEquals(listOf(PROVIDER_A, PROVIDER_B), r.providersAsked)

        r.queue(PHONE_DEVICE)
        runCurrent()

        assertEquals(3, r.asked.size)
    }

    @Test
    fun providerWithoutResult_comesAfterTheOthersForAnotherPhone_untilAPhoneItWokeArrives() = runTest {
        val r = rig()
        r.world.identity.pushTargets[SECOND_PHONE_DEVICE] = PushTarget.Fcm(PROJECT, "token-2")
        r.world.identity.pushTargets[THIRD_PHONE_DEVICE] = PushTarget.Fcm(PROJECT, "token-3")
        r.queue(PHONE_DEVICE)
        runCurrent()
        r.answer()
        advanceTimeBy(r.config.pushWakeMessageArrivalWait + 1.seconds)
        assertEquals(PROVIDER_B, r.providersAsked.last())
        r.answer(PacketNackReason.DECLINED)
        runCurrent()

        r.queue(SECOND_PHONE_DEVICE)
        runCurrent()
        assertEquals(PROVIDER_B, r.providersAsked.last(), "A's push had no result")

        // The first phone was only switched off: the push service held A's push for it.
        r.phoneArrives()
        runCurrent()
        r.queue(THIRD_PHONE_DEVICE)
        runCurrent()
        assertEquals(PROVIDER_A, r.providersAsked.last())
    }

    @Test
    fun providers_theMoreReliableIsAskedFirst() = runTest {
        val r = rig()
        r.scores.reliability += mapOf(PROVIDER_A to 0.2, PROVIDER_B to 0.9)
        r.availability.start(backgroundScope, LOCAL_DEVICE)

        r.queue(PHONE_DEVICE)
        runCurrent()

        assertEquals(listOf(PROVIDER_B), r.providersAsked)
    }

    @Test
    fun noProviderLinked_oneIsAskedAsSoonAsItsLinkComesUp() = runTest {
        val r = rig(linked = emptyArray())
        r.queue(PHONE_DEVICE)
        advanceTimeBy(20.minutes)
        assertTrue(r.asked.isEmpty())

        r.world.openLink(PROVIDER_B)
        runCurrent()

        assertEquals(listOf(PROVIDER_B), r.providersAsked)
    }

    @Test
    fun phoneArrives_endsTheWake_andAMessageStillNotDeliveredMayOweItAgain() = runTest {
        val r = rig()
        val sent = r.queue(PHONE_DEVICE)
        runCurrent()
        r.answer()
        advanceTimeBy(5.seconds)

        r.phoneArrives()
        advanceTimeBy(r.config.relayBackupAfter - 1.seconds)

        assertEquals(1, r.asked.size)
        assertEquals(PushWakeMark.WANTED, r.outbox.pushWakeOf(sent.packetId))
    }

    @Test
    fun messageExpires_endsTheWake() = runTest {
        val r = rig()
        r.queue(PHONE_DEVICE, lifetime = 20.seconds)
        runCurrent()
        r.answer(PacketNackReason.UNAVAILABLE)
        runCurrent()

        advanceTimeBy(20.seconds)
        val asked = r.asked.size
        advanceTimeBy(60.minutes)

        assertEquals(asked, r.asked.size)
    }

    @Test
    fun restart_aWakeStillOwed_goesOn() = runTest {
        val outbox = TrackingPacketOutbox()
        val before = rig(linked = emptyArray(), outbox = outbox)
        before.queue(PHONE_DEVICE)
        runCurrent()

        val after = rig(PROVIDER_A, outbox = outbox)

        assertEquals(listOf(PROVIDER_A), after.providersAsked)
    }

    @Test
    fun deferredMessage_hasNoRow_andWakesThePhoneAllTheSame() = runTest {
        val r = rig()

        r.wakes.messageDeferred(PHONE_DEVICE, MessageId(Uuid.random()))
        runCurrent()

        assertEquals(listOf(PROVIDER_A), r.providersAsked)
    }

    @Test
    fun deferredMessage_desktopConfirms_leavesThePhoneAsleep() = runTest {
        val r = rig(PROVIDER_A, DESKTOP_DEVICE)
        val message = MessageId(Uuid.random())

        r.wakes.messageDeferred(PHONE_DEVICE, message)
        val toDesktop = r.queue(DESKTOP_DEVICE, message)
        advanceTimeBy(1.seconds)
        r.ack(toDesktop)
        advanceTimeBy(5.minutes)

        assertTrue(r.asked.isEmpty())
    }

    @Test
    fun deferredMessage_phoneLinkedAndJustHeardFrom_wakesNobody() = runTest {
        val r = rig()
        r.phoneArrives()
        runCurrent()

        r.wakes.messageDeferred(PHONE_DEVICE, MessageId(Uuid.random()))
        advanceTimeBy(1.minutes)

        assertTrue(r.asked.isEmpty())
    }

    @Test
    fun deferredMessage_phoneArrivesWhileADesktopMayStillConfirm_wakesNobody() = runTest {
        val r = rig(PROVIDER_A, DESKTOP_DEVICE)
        r.wakes.messageDeferred(PHONE_DEVICE, MessageId(Uuid.random()))
        advanceTimeBy(r.config.pushDesktopAckWait / 2)

        r.phoneArrives()
        advanceTimeBy(r.config.pushDesktopAckWait)

        assertTrue(r.asked.isEmpty())
    }

    @Test
    fun desktopConfirms_beforeThePhonesRowIsThere_leavesThePhoneAsleep() = runTest {
        val r = rig(PROVIDER_A, DESKTOP_DEVICE)
        val message = MessageId(Uuid.random())

        r.wakes.messageConfirmed(DESKTOP_DEVICE, message)
        runCurrent()
        r.queue(PHONE_DEVICE, message)
        r.wakes.messageDeferred(PHONE_DEVICE, message)
        advanceTimeBy(1.minutes)

        assertTrue(r.asked.isEmpty())
    }

    @Test
    fun call_wakesThePhoneAtOnce_whateverIsLinked() = runTest {
        val r = rig(PROVIDER_A, PHONE_DEVICE, DESKTOP_DEVICE)

        r.wakes.callRinging(listOf(PHONE_DEVICE, DESKTOP_DEVICE), RINGING)
        runCurrent()

        assertEquals(PHONE_DEVICE, (SystemPayload.decode(r.asked.single().routingHeader) as SystemPayload.PushWake).targetDeviceId)
    }

    @Test
    fun call_whileAMessageWakeWaits_asksOnItsOwn() = runTest {
        val r = rig()
        r.queue(PHONE_DEVICE)
        runCurrent()
        r.answer()
        advanceTimeBy(1.seconds)

        r.wakes.callRinging(listOf(PHONE_DEVICE), RINGING)
        runCurrent()

        assertEquals(2, r.asked.size)
    }

    @Test
    fun call_goesFasterThroughTheProviders_andStopsWithTheRinging() = runTest {
        val r = rig()

        r.wakes.callRinging(listOf(PHONE_DEVICE), RINGING)
        advanceTimeBy(r.config.pushWakeCallAttemptTimeout + 100.milliseconds)
        assertEquals(listOf(PROVIDER_A, PROVIDER_B), r.providersAsked)

        advanceTimeBy(RINGING)
        val asked = r.asked.size
        advanceTimeBy(10.minutes)
        assertEquals(asked, r.asked.size)
    }

    @Test
    fun call_endedByTheCaller_stops() = runTest {
        val r = rig(linked = emptyArray())
        r.wakes.callRinging(listOf(PHONE_DEVICE), RINGING)
        runCurrent()

        r.wakes.callEnded(listOf(PHONE_DEVICE))
        runCurrent()
        r.world.openLink(PROVIDER_A)
        advanceTimeBy(10.seconds)

        assertTrue(r.asked.isEmpty())
    }

    @Test
    fun ownGateway_servesThePhone_pushesItselfWithoutAPacket() = runTest {
        val r = rig()
        r.ownGateway.served = setOf(PHONE_DEVICE)

        r.queue(PHONE_DEVICE)
        advanceTimeBy(5.seconds)

        assertEquals(listOf(LOCAL_DEVICE to PHONE_DEVICE), r.ownGateway.forwarded)
        assertTrue(r.asked.isEmpty())
    }

    @Test
    fun ownGateway_fails_theOthersAreAsked() = runTest {
        val r = rig()
        r.ownGateway.served = setOf(PHONE_DEVICE)
        r.ownGateway.answer = { WakeAnswer.UNAVAILABLE }

        r.queue(PHONE_DEVICE)
        runCurrent()

        assertEquals(1, r.ownGateway.forwarded.size)
        assertEquals(listOf(PROVIDER_A), r.providersAsked)
    }

    @Test
    fun ownGateway_failsAndNobodyElseIsLinked_isTriedAgainAfterTheBackoffOnly() = runTest {
        val r = rig(linked = emptyArray())
        r.ownGateway.served = setOf(PHONE_DEVICE)
        r.ownGateway.answer = { WakeAnswer.UNAVAILABLE }

        r.queue(PHONE_DEVICE)
        advanceTimeBy(r.config.candidateRetryDelay - 1.seconds)
        assertEquals(1, r.ownGateway.forwarded.size)
        advanceTimeBy(2.seconds)

        assertEquals(2, r.ownGateway.forwarded.size)
    }

    @Test
    fun ownGateway_slow_isNotAskedTwice_andHoldsNoOtherPhoneUp() = runTest {
        val r = rig()
        r.world.identity.pushTargets[SECOND_PHONE_DEVICE] = PushTarget.Fcm(PROJECT, "token-2")
        r.ownGateway.served = setOf(PHONE_DEVICE)
        val answer = CompletableDeferred<WakeAnswer>()
        r.ownGateway.answer = { answer.await() }

        r.queue(PHONE_DEVICE)
        r.queue(SECOND_PHONE_DEVICE)
        advanceTimeBy(2.minutes)

        assertEquals(1, r.ownGateway.forwarded.size)
        assertTrue(r.asked.isNotEmpty())
        answer.complete(WakeAnswer.ACCEPTED)
    }

    private companion object {
        const val PROJECT = "network-push"
        val PROVIDER_A = OTHER_GATEWAY_DEVICE

        /** How long a call rings. */
        val RINGING = 45.seconds
        val PROVIDER_B = SENDER_DEVICE
    }

    @Test
    fun busy_untilTheProviderAcceptedAndThePhoneHadTimeToArrive() = runTest {
        val r = rig(PROVIDER_A)
        assertFalse(r.wakes.busy.first())

        r.queue(PHONE_DEVICE)
        runCurrent()
        assertTrue(r.wakes.busy.first(), "the provider is asked")
        r.answer()
        runCurrent()
        assertTrue(r.wakes.busy.first(), "the phone may be on its way")
        advanceTimeBy(r.config.pushWakeMessageArrivalWait)
        r.answer()
        advanceTimeBy(r.config.pushWakeMessageArrivalWait + 1.seconds)

        assertFalse(r.wakes.busy.first(), "waits for its next attempt")
    }

    @Test
    fun busy_whileADesktopMayConfirm_andNotOnceItDid() = runTest {
        val r = rig(PROVIDER_A, DESKTOP_DEVICE)
        val message = MessageId(Uuid.random())

        r.queue(PHONE_DEVICE, message)
        val toDesktop = r.queue(DESKTOP_DEVICE, message)
        runCurrent()
        assertTrue(r.wakes.busy.first())
        r.ack(toDesktop)
        advanceTimeBy(r.config.pushDesktopAckWait + 1.seconds)

        assertFalse(r.wakes.busy.first())
    }

    @Test
    fun busy_noProviderLinked_endsWithTheFirstTry() = runTest {
        val r = rig(linked = emptyArray())

        r.queue(PHONE_DEVICE)
        advanceTimeBy(1.seconds)

        assertFalse(r.wakes.busy.first())
    }

    @Test
    fun busy_phoneArrives_ends() = runTest {
        val r = rig()
        r.queue(PHONE_DEVICE)
        runCurrent()

        r.phoneArrives()
        advanceTimeBy(1.seconds)

        assertFalse(r.wakes.busy.first())
    }

    @Test
    fun busy_thirdAttemptAccepted_endsWithTheLastArrivalWait_notTheBackoff() = runTest {
        val r = rig(PROVIDER_A)
        r.queue(PHONE_DEVICE)
        repeat(2) { attempt ->
            runCurrent()
            r.answer(PacketNackReason.UNAVAILABLE)
            advanceTimeBy(r.config.candidateRetryDelayAfter(attempt))
        }
        runCurrent()

        r.answer()
        advanceTimeBy(r.config.pushWakeMessageArrivalWait + 1.milliseconds)
        r.answer()
        advanceTimeBy(r.config.pushWakeMessageArrivalWait - 1.seconds)
        assertTrue(r.wakes.busy.first())
        advanceTimeBy(2.seconds)

        assertFalse(r.wakes.busy.first())
    }

    @Test
    fun busy_filedAgainWhileTheRequestIsOut_endsWithItsRefusal() = runTest {
        val r = rig(PROVIDER_A)
        r.queue(PHONE_DEVICE)
        runCurrent()
        r.queue(PHONE_DEVICE)
        runCurrent()
        assertEquals(1, r.asked.size)

        r.answer(PacketNackReason.DECLINED)
        advanceTimeBy(1.seconds)

        assertFalse(r.wakes.busy.first())
    }

    @Test
    fun awaitingFirstAck_untilTheAck() = runTest {
        val r = rig(PROVIDER_A, PHONE_DEVICE)

        val sent = r.queue(PHONE_DEVICE)
        runCurrent()
        assertTrue(r.processor.awaitingFirstAck.first())
        r.ack(sent)

        assertFalse(r.processor.awaitingFirstAck.first())
    }

    @Test
    fun handOver_besideTheRunningOutbox_waitsForWhatItAlreadyClaimed() = runTest {
        val r = rig(PROVIDER_A, PHONE_DEVICE)
        val held = CompletableDeferred<Unit>()
        r.world.webRtc.beforeSend = { held.await() }
        r.queue(PHONE_DEVICE)
        runCurrent()

        val handedOver = async { r.processor.handOverToRelays() }
        runCurrent()
        assertFalse(handedOver.isCompleted, "the outbox's own loop is still sending it")
        held.complete(Unit)
        runCurrent()

        assertTrue(handedOver.isCompleted)
    }

    @Test
    fun handOver_unconfirmed_owesTheWakeWithoutTheUsualWait() = runTest {
        val r = rig(PROVIDER_A, PHONE_DEVICE)
        r.queue(PHONE_DEVICE)

        r.processor.handOverToRelays()
        runCurrent()

        assertTrue(r.wakes.busy.first(), "its delivery was reported as doubtful")
    }

    @Test
    fun awaitingFirstAck_deadLink_endsWhereTheWakeBecomesOwed() = runTest {
        val r = rig(PROVIDER_A, PHONE_DEVICE)
        r.queue(PHONE_DEVICE)

        advanceTimeBy(r.config.relayBackupAfter - 1.milliseconds)
        assertTrue(r.processor.awaitingFirstAck.first())
        advanceTimeBy(2.milliseconds)

        assertFalse(r.processor.awaitingFirstAck.first())
        assertTrue(r.wakes.busy.first())
    }

    @Test
    fun userTraffic_countsTheFirstSendOnly() = runTest {
        val r = rig(PHONE_DEVICE)
        val sentAt = r.clock.now()

        r.queue(PHONE_DEVICE)
        advanceTimeBy(2.minutes)

        assertTrue(r.world.webRtc.sendEnvelopeCalls.count { it.first == PHONE_DEVICE } > 1, "sent again without an ACK")
        assertEquals(sentAt, r.world.ctx.userTraffic.lastAt.value)
    }

    @Test
    fun userTraffic_doesNotCountWhatGoesUntagged() = runTest {
        val r = rig(PHONE_DEVICE)

        r.processor.enqueueAndWake(
            r.world.ctx.envelope(
                packetType = PacketType.MESSAGE,
                target = PHONE_DEVICE,
                routingHeader = byteArrayOf(1),
                expiresAt = r.clock.now() + 1.hours,
                dispositionRequested = true,
            ),
            nextRetryAt = r.clock.now(),
        )
        runCurrent()

        assertEquals(1, r.world.webRtc.sendEnvelopeCalls.count { it.first == PHONE_DEVICE })
        assertEquals(null, r.world.ctx.userTraffic.lastAt.value)
    }

    @Test
    fun messageDeferred_thePhoneComesAndGoesWhileTheDesktopIsAwaited_owesNothing() = runTest {
        val r = rig(PROVIDER_A, DESKTOP_DEVICE)
        r.wakes.messageDeferred(PHONE_DEVICE, MessageId(Uuid.random()))
        runCurrent()
        assertTrue(r.wakes.busy.first())

        r.world.openLink(PHONE_DEVICE)
        runCurrent()
        assertFalse(r.wakes.busy.first())
        r.world.closeLink(PHONE_DEVICE)
        advanceTimeBy(5.minutes)

        assertTrue(r.asked.isEmpty())
    }

    /** [PHONE_DEVICE] with a target that only alerts its user, which the [linked] desktops push to. */
    private fun TestScope.alertRig(vararg linked: PeerId = arrayOf(PROVIDER_A, PROVIDER_B)): Rig = rig(*linked).also {
        it.world.identity.pushTargets[PHONE_DEVICE] = PushTarget.Alert("https://push.example/KEY")
        it.world.identity.deviceTypes[PROVIDER_A] = DeviceType.DESKTOP
        it.world.identity.deviceTypes[PROVIDER_B] = DeviceType.DESKTOP
    }

    @Test
    fun alertTarget_oneAcceptedPush_endsTheWakeForThatMessage() = runTest {
        val r = alertRig()
        val sent = r.queue(PHONE_DEVICE)
        runCurrent()

        r.answer()
        advanceTimeBy(3.hours)

        assertEquals(1, r.asked.size)
        assertEquals(PushWakeMark.NONE, r.outbox.pushWakeOf(sent.packetId))
        assertTrue(r.wakes.unwakeableAccounts.value.isEmpty())
    }

    @Test
    fun alertTarget_onlyOneProvider_doesNotPushAgain() = runTest {
        val r = alertRig(PROVIDER_A)
        r.queue(PHONE_DEVICE)
        runCurrent()

        r.answer()
        advanceTimeBy(3.hours)

        assertEquals(1, r.asked.size)
    }

    @Test
    fun alertTarget_aNewMessage_alertsAgain_andTheProviderIsNotDoubted() = runTest {
        val r = alertRig()
        r.queue(PHONE_DEVICE)
        runCurrent()
        val first = r.providersAsked.single()
        r.answer()
        advanceTimeBy(5.minutes)

        r.queue(PHONE_DEVICE)
        runCurrent()

        assertEquals(listOf(first, first), r.providersAsked)
    }

    @Test
    fun alertTarget_providerUnavailable_theNextIsAsked() = runTest {
        val r = alertRig()
        r.queue(PHONE_DEVICE)
        runCurrent()

        r.answer(PacketNackReason.UNAVAILABLE)
        runCurrent()

        assertEquals(setOf(PROVIDER_A, PROVIDER_B), r.providersAsked.toSet())
    }

    @Test
    fun alertTarget_handedOverMessage_alertsOnce() = runTest {
        val r = alertRig()
        r.wakes.messageDeferred(PHONE_DEVICE, MessageId(Uuid.random()))
        runCurrent()

        r.answer()
        advanceTimeBy(1.hours)

        assertEquals(1, r.asked.size)
        assertFalse(r.wakes.busy.first())
    }
}
