package org.yapyap.testnet

import org.yapyap.testnet.BigFileNetwork.Companion.HUGE_BYTES
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The device [pick]ed is interrupted while Bob pulls a big file from Alice: the pull goes on where it stopped. Each side
 * is a class with a network of its own, so that they can run at the same time.
 */
abstract class PullInterruptedTests internal constructor(
    private val label: String,
    private val pick: (BigFileNetwork) -> Desktop,
    private val home: (BigFileNetwork) -> Home,
) {
    /** One test, so that one network serves every interruption and the result shows which of them fail. */
    @Test
    fun pullInterrupted_goesOnWhereItStopped() = BigFileNetwork(label).use { network ->
        val device = pick(network)
        val interruptions = mapOf<String, () -> Unit>(
            "crashes" to { device.crash(); device.start() },
            "closes the app" to { device.close(); device.start() },
            "freezes for a while" to { device.freeze(); Thread.sleep(SILENT.inWholeMilliseconds); device.unfreeze() },
            "has a router that carries nothing for a while" to {
                home(network).cutOff()
                Thread.sleep(SILENT.inWholeMilliseconds)
                home(network).reconnect()
            },
            "moves to another network" to { network.move(device, network.sandbox.home("cafe")) },
        )
        val failures = interruptions.mapNotNull { (what, interrupt) ->
            runCatching { pullInterruptedBy(network, "${device.name} $what", interrupt) }.exceptionOrNull()
                ?.let { "$what: ${it.message}" }
        }
        assertEquals(emptyList(), failures)
    }

    private fun pullInterruptedBy(network: BigFileNetwork, what: String, interrupt: () -> Unit) {
        val bob = network.bob
        val file = network.send(HUGE_BYTES)
        bob.command("download", file.id)
        await("the first part at bob", 5.minutes) { (bob.file(file.id).receivedBytes ?: 0) > HUGE_BYTES / 10 }
        val before = checkNotNull(bob.file(file.id).receivedBytes) { "it arrived before $what" }
        network.sandbox.note("$what with $before bytes at bob")
        interrupt()
        bob.awaitRunning()
        network.alice.awaitRunning()
        val after = bob.file(file.id)
        network.sandbox.note("after '$what' bob has: $after")
        assertTrue(after.receivedBytes?.let { it >= before } ?: true, "started again: $before bytes, then $after")
        network.awaitAt(bob, file)
        network.clean(file)
    }

    private companion object {
        val SILENT = 60.seconds
    }
}

class ReceiverInterruptedTest : PullInterruptedTests("pull-receiver", { it.bob }, { it.bobHome })

class HolderInterruptedTest : PullInterruptedTests("pull-holder", { it.alice }, { it.aliceHome })
