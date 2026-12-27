package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.GENESIS_DEVICE
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.OTHER
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.OTHER_DEVICE
import org.yapyap.protocol.envelopes.GlobalEventPayload
import kotlin.test.Test
import kotlin.test.assertEquals

/** Who may set the policy source and to what (docs/modules/updates.md §2.2): admins only, https or empty. */
class GlobalFoldNetworkPolicySourceTest {

    /** The owner account and a sponsored member account with one device. */
    private val world = FoldWorld.standard().apply { addOtherAccount() }

    private fun source(url: String) = GlobalEventPayload.SetNetworkPolicySource(url)

    private suspend fun currentSource() = world.fold().output.networkPolicySourceNodeId

    @Test
    fun source_byAMember_isIgnored() = runTest {
        val set = world.append(GENESIS_DEVICE, source("https://a.example/network.toml"))
        val byMember = world.append(OTHER_DEVICE, source("https://evil.example/network.toml"))
        assertEquals(set, currentSource())
        assertEquals(VerificationState.VERIFIED, world.fold().verdicts.getValue(byMember))
    }

    @Test
    fun source_byAGrantedAdmin_counts() = runTest {
        world.append(GENESIS_DEVICE, GlobalEventPayload.GrantAdmin(OTHER))
        val set = world.append(OTHER_DEVICE, source("https://b.example/network.toml"))
        assertEquals(set, currentSource())
    }

    @Test
    fun source_byAnAdminAfterTheirDemotion_isIgnored() = runTest {
        world.append(GENESIS_DEVICE, GlobalEventPayload.GrantAdmin(OTHER))
        world.append(GENESIS_DEVICE, GlobalEventPayload.RemoveAdmin(OTHER))
        world.append(OTHER_DEVICE, source("https://b.example/network.toml"))
        assertEquals(null, currentSource())
    }

    @Test
    fun source_notHttps_isIgnored() = runTest {
        val set = world.append(GENESIS_DEVICE, source("https://a.example/network.toml"))
        val plain = world.append(GENESIS_DEVICE, source("http://a.example/network.toml"))
        assertEquals(set, currentSource())
        assertEquals(VerificationState.VERIFIED, world.fold().verdicts.getValue(plain))
    }

    @Test
    fun source_byABannedDeviceOfAGrantedAdmin_isIgnored() = runTest {
        world.append(GENESIS_DEVICE, GlobalEventPayload.GrantAdmin(OTHER))
        world.append(GENESIS_DEVICE, GlobalEventPayload.RemoveDevice(OTHER_DEVICE))
        world.append(OTHER_DEVICE, source("https://b.example/network.toml"))
        assertEquals(null, currentSource())
    }
}
