package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.GENESIS_DEVICE
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.MEMBER_DEVICE
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.OTHER
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.OTHER_DEVICE
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.OWNER
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.VALID_SIGNATURE
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.key
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.PushTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The rules shared by every event where the latest valid one replaces the one before: account metadata, device
 * services, push target, signed prekey and the network's policy source.
 */
class GlobalFoldReplacingEventTest {

    private class Kind(
        val name: String,
        /** The subject is the author device, so removing the device removes what it set. */
        val deviceScoped: Boolean,
        /** Distinct valid content per [n]. */
        val event: (n: Int) -> GlobalEventPayload,
        /** The node the fold names as current for [device]'s (or the owner account's, or the network's) value. */
        val current: (FoldOutput, device: PeerId) -> MessageId?,
        /** The event that withdraws the value, where the kind has one. */
        val clearing: GlobalEventPayload? = null,
    )

    private val kinds = listOf(
        Kind(
            name = "account metadata",
            deviceScoped = false,
            event = {
                GlobalEventPayload.UpdateAccountMetadata(
                    entries = listOf(MetadataEntry("name", "name-$it")),
                    media = listOf(MediaEntry("avatar", MediaRef(FileId("a".repeat(64)), "image/png", 100, null))),
                )
            },
            current = { output, _ -> output.accounts[OWNER]?.metadataNodeId },
        ),
        Kind(
            name = "device services",
            deviceScoped = true,
            event = {
                GlobalEventPayload.SetDeviceServices(
                    listOf(DeviceService.PushGateway(FcmClientConfig("project-$it", "1:2:android:3", "api-key", "2"))),
                )
            },
            current = { output, device -> output.devices[device]?.servicesNodeId },
            clearing = GlobalEventPayload.SetDeviceServices(emptyList()),
        ),
        Kind(
            name = "push target",
            deviceScoped = true,
            event = { GlobalEventPayload.SetPushTarget(PushTarget.Fcm("project", "token-$it")) },
            current = { output, device -> output.devices[device]?.pushTargetNodeId },
            clearing = GlobalEventPayload.SetPushTarget(null),
        ),
        Kind(
            name = "signed prekey",
            deviceScoped = true,
            event = { GlobalEventPayload.SetSignedPreKey(key(60 + 10 * it), VALID_SIGNATURE) },
            current = { output, device -> output.devices[device]?.signedPreKeyNodeId },
        ),
        Kind(
            name = "network policy source",
            deviceScoped = false,
            event = { GlobalEventPayload.SetNetworkPolicySource("https://$it.example/network.toml") },
            current = { output, _ -> output.networkPolicySourceNodeId },
            clearing = GlobalEventPayload.SetNetworkPolicySource(""),
        ),
    )

    private val deviceKinds = kinds.filter { it.deviceScoped }

    @Test
    fun fold_noEvent_nothingIsCurrent() = runTest {
        val world = FoldWorld.standard()
        world.addOtherAccount()
        val output = world.fold().output
        assertEquals(setOf(GENESIS_DEVICE, MEMBER_DEVICE, OTHER_DEVICE), output.devices.keys)
        for (kind in kinds) assertNull(kind.current(output, MEMBER_DEVICE), kind.name)
    }

    @Test
    fun fold_eventByLiveDevice_becomesCurrent() = runTest {
        for (kind in kinds) {
            val world = FoldWorld.standard()
            val id = world.append(MEMBER_DEVICE, kind.event(1))
            val result = world.fold()
            assertEquals(id, kind.current(result.output, MEMBER_DEVICE), kind.name)
            assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(id), kind.name)
        }
    }

    @Test
    fun fold_twoSequential_laterIsCurrentAndBothVerified() = runTest {
        for (kind in kinds) {
            for (second in listOfNotNull(kind.event(2), kind.clearing)) {
                val world = FoldWorld.standard()
                val first = world.append(MEMBER_DEVICE, kind.event(1))
                val later = world.append(MEMBER_DEVICE, second)
                val result = world.fold()
                val case = "${kind.name}, then $second"
                assertEquals(later, kind.current(result.output, MEMBER_DEVICE), case)
                assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(first), case)
                assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(later), case)
            }
        }
    }

    @Test
    fun fold_concurrentPair_laterInCanonicalOrderWinsAndSwappingTheOrderSwapsTheWinner() = runTest {
        for (kind in kinds) {
            val world = FoldWorld.standard()
            val frontier = world.order.toSet()
            val a = world.detached(MEMBER_DEVICE, kind.event(1), frontier)
            val b = world.detached(MEMBER_DEVICE, kind.event(2), frontier)
            val forward = world.fold(world.order + listOf(a, b))
            val backward = world.fold(world.order + listOf(b, a))
            assertEquals(b, kind.current(forward.output, MEMBER_DEVICE), kind.name)
            assertEquals(a, kind.current(backward.output, MEMBER_DEVICE), kind.name)
        }
    }

    @Test
    fun fold_byRemovedDeviceAfterItsRemoval_isNotApplied() = runTest {
        for (kind in kinds) {
            val world = FoldWorld.standard()
            world.append(GENESIS_DEVICE, GlobalEventPayload.RemoveDevice(MEMBER_DEVICE))
            val id = world.append(MEMBER_DEVICE, kind.event(1))
            val result = world.fold()
            assertEquals(setOf(MEMBER_DEVICE), result.tombstonedDevices, kind.name)
            assertNull(result.output.devices[MEMBER_DEVICE], kind.name)
            assertNull(kind.current(result.output, MEMBER_DEVICE), kind.name)
            assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(id), kind.name)
        }
    }

    @Test
    fun fold_backdatedByRemovedDevice_isNotApplied() = runTest {
        for (kind in kinds) {
            val world = FoldWorld.standard()
            val frontier = world.order.toSet()
            val ban = world.detached(GENESIS_DEVICE, GlobalEventPayload.RemoveDevice(MEMBER_DEVICE), frontier)
            val backdated = world.detached(MEMBER_DEVICE, kind.event(1), frontier)
            val result = world.fold(world.order + listOf(backdated, ban))
            assertEquals(setOf(MEMBER_DEVICE), result.tombstonedDevices, kind.name)
            assertNull(result.output.devices[MEMBER_DEVICE], kind.name)
            assertNull(kind.current(result.output, MEMBER_DEVICE), kind.name)
            assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(backdated), kind.name)
        }
    }

    @Test
    fun fold_authorUnknown_staysPendingWithoutEffect() = runTest {
        val stranger = PeerId("dev-stranger")
        for (kind in kinds) {
            val world = FoldWorld.standard()
            val known = world.append(MEMBER_DEVICE, kind.event(1))
            val id = world.append(stranger, kind.event(2))
            val result = world.fold()
            assertNull(result.output.devices[stranger], kind.name)
            assertEquals(known, kind.current(result.output, MEMBER_DEVICE), kind.name)
            assertEquals(VerificationState.PENDING, result.verdicts[id], kind.name)
        }
    }

    @Test
    fun fold_authorDeviceRemovedAfterwards_dropsOnlyWhatIsDeviceScoped() = runTest {
        for (kind in kinds) {
            val world = FoldWorld.standard()
            val id = world.append(MEMBER_DEVICE, kind.event(1))
            world.append(GENESIS_DEVICE, GlobalEventPayload.RemoveDevice(MEMBER_DEVICE))
            val result = world.fold()
            assertEquals(setOf(MEMBER_DEVICE), result.tombstonedDevices, kind.name)
            assertNull(result.output.devices[MEMBER_DEVICE], kind.name)
            assertEquals(id.takeUnless { kind.deviceScoped }, kind.current(result.output, MEMBER_DEVICE), kind.name)
            assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(id), kind.name)
        }
    }

    @Test
    fun fold_authorAccountRemovedAfterwards_dropsItsDevice() = runTest {
        for (kind in deviceKinds) {
            val world = FoldWorld.standard()
            world.addOtherAccount()
            world.append(OTHER_DEVICE, kind.event(1))
            world.append(GENESIS_DEVICE, GlobalEventPayload.RemoveAccount(OTHER))
            val result = world.fold()
            assertEquals(setOf(OTHER_DEVICE), result.tombstonedDevices, kind.name)
            assertNull(result.output.devices[OTHER_DEVICE], kind.name)
        }
    }

    @Test
    fun fold_eventByOneDevice_leavesOtherDevicesUntouched() = runTest {
        for (kind in deviceKinds) {
            val world = FoldWorld.standard()
            world.append(MEMBER_DEVICE, kind.event(1))
            assertNull(kind.current(world.fold().output, GENESIS_DEVICE), kind.name)
        }
    }

    @Test
    fun fold_eventsOfDifferentKinds_areTrackedApart() = runTest {
        val world = FoldWorld.standard()
        val ids = kinds.associateWith { world.append(MEMBER_DEVICE, it.event(1)) }
        val output = world.fold().output
        for ((kind, id) in ids) assertEquals(id, kind.current(output, MEMBER_DEVICE), kind.name)
    }
}
