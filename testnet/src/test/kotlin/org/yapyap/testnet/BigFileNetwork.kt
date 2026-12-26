package org.yapyap.testnet

import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/** Alice and Bob, each behind a router and with other networks to move to, and the files Alice sends him. */
internal class BigFileNetwork(label: String) : AutoCloseable {
    val sandbox = Sandbox(label)
    val aliceHome: Home
    val bobHome: Home
    val alice: Desktop
    val bob: Desktop
    private val location = HashMap<Desktop, Home>()

    init {
        try {
            sandbox.stun()
            aliceHome = sandbox.home("alice")
            bobHome = sandbox.home("bob")
            alice = sandbox.desktop("alice", home = aliceHome)
            bob = sandbox.desktop("bob", sponsor = alice, home = bobHome)
            location += mapOf(alice to aliceHome, bob to bobHome)
            sandbox.shareRoom(ROOM, alice, bob)
        } catch (e: Throwable) {
            sandbox.close()
            throw e
        }
    }

    fun move(device: Desktop, home: Home) {
        if (location[device] == home) return
        sandbox.note("${device.name} moves to ${home.network.substringAfterLast("-home-")}")
        sandbox.disconnect(device)
        sandbox.connect(device, home)
        location[device] = home
    }

    /** Alice sends a file of [bytes]; returns once [receiver] knows of it. */
    fun send(bytes: Long, room: String = ROOM, receiver: Desktop = bob): SentFile {
        val path = alice.makeFile("big-${System.nanoTime()}", bytes)
        val file = SentFile(alice.sendFile(room, path), path, alice.checksumAt(path))
        await("the message at ${receiver.name}", 3.minutes) { receiver.knowsFile(room, file.id) }
        return file
    }

    fun awaitAt(device: Desktop, file: SentFile) {
        val took = await("the file at ${device.name}", ARRIVES) { device.file(file.id).isHere }
        assertEquals(file.checksum, device.checksum(file.id))
        sandbox.note("the file is at ${device.name} after $took")
    }

    /** Frees the space of a file that is no longer needed. */
    fun clean(file: SentFile) {
        bob.command("delete-file", file.id)
        alice.removeFile(file.path)
    }

    override fun close() = sandbox.close()

    data class SentFile(val id: String, val path: String, val checksum: String)

    companion object {
        private const val ROOM = "files"

        /** Below and above what is fetched without being asked for (`autoDownloadMaxBytes`, 250 MiB). */
        const val BIG_BYTES = 150L * 1024 * 1024
        const val HUGE_BYTES = 1024L * 1024 * 1024
        private val ARRIVES = 15.minutes
    }
}
