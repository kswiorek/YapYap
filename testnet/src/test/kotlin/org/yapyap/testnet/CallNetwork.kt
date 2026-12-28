package org.yapyap.testnet

import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Alice, Bob and Carol, who reach each other directly and share a room to call in; Alice and Bob are friends too. With
 * [bobIsOlder] Bob's desktop runs the older version. Every microphone hears a steady tone, so whoever is in a call
 * arrives at the others with a level above silence.
 */
internal class CallNetwork(label: String, bobIsOlder: Boolean = false) : AutoCloseable {
    val sandbox = Sandbox(label)
    val alice: Desktop
    lateinit var bob: Desktop private set
    lateinit var carol: Desktop private set
    val everyone get() = listOf(alice, bob, carol)

    init {
        try {
            alice = sandbox.desktop("alice")
            inParallel(
                { bob = sandbox.desktop("bob", sponsor = alice, older = bobIsOlder) },
                { carol = sandbox.desktop("carol", sponsor = alice) },
            )
            await("everybody knowing everybody", 2.minutes) {
                everyone.all { device -> device.command("accounts").lines().size == everyone.size }
            }
            sandbox.befriend(alice, bob)
            alice.command("create-room", GROUP, "bob", "carol")
            await("the room at everybody", 2.minutes) { everyone.all { GROUP in it.command("rooms").lines() } }
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    /** Everybody is on and in no call, and nothing rings. */
    fun reset() {
        everyone.filterNot { it.isOn }.forEach { it.start() }
        everyone.forEach { it.awaitOnline() }
        everyone.forEach {
            it.command("mute", "false")
            it.command("hang-up")
        }
        await("no call left", 1.minutes) {
            everyone.all {
                it.command("ringing").isEmpty() && it.peersInCall().isEmpty()
            }
        }
    }

    /** Everybody joins the call in the room and hears everybody. */
    fun callEverybody() {
        everyone.forEach { it.command("call", GROUP) }
        for (listener in everyone) awaitHearing(listener, *(everyone - listener).map { it.name }.toTypedArray())
    }

    fun awaitHearing(listener: Desktop, vararg speakers: String) {
        val took = await("${listener.name} hearing ${speakers.joinToString()}", 1.minutes) {
            listener.peersInCall().filter { it.audible }.map { it.account }.containsAll(speakers.toList())
        }
        sandbox.note("${listener.name} hears ${speakers.joinToString()} after $took")
    }

    override fun close() = sandbox.close()

    companion object {
        const val GROUP = "group"
    }
}
