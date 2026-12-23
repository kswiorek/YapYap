package org.yapyap.testnet

import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * One private network (docs/testnet.md): a Tor network of its own and the devices added to it, on a podman network
 * without a way out. [close] saves every device's log and removes all of it.
 */
internal class Sandbox(label: String) : AutoCloseable {
    private val id = "yapyap-testnet-$label-${ProcessHandle.current().pid()}"
    /** Devices are added from several threads (see [inParallel]). */
    private val devices = CopyOnWriteArrayList<SimulatedDevice>()
    private val shared = Files.createTempDirectory(id).toFile()
    private val logDirectory = File(System.getProperty("testnet.logs"), label)

    init {
        // The relay runs as a user of its own, which has to read this too.
        shared.setReadable(true, false)
        shared.setExecutable(true, false)
        try {
            podman("network", "create", "--internal", id)
            podman("run", "--detach", "--name", "$id-tor", "--network", id, "yapyap-testnet-tor")
            await("the Tor network", 2.minutes) {
                podman("logs", "$id-tor").lines().count { "Bootstrapped 100%" in it } >= TOR_RELAYS_NEEDED
            }
            File(shared, "client.torrc").writeText(podman("exec", "$id-tor", "cat", "/shared/client.torrc") + "\n")
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    /** Adds a desktop; without a [sponsor] it founds the network, else it joins as a new account. */
    fun desktop(name: String, sponsor: Desktop? = null): Desktop {
        val desktop = Desktop(name, run(name, "yapyap-testnet-node"))
        devices += desktop
        await("$name waiting for its setup", 60.seconds) { desktop.command("state") == "SetupRequired" }
        if (sponsor == null) {
            desktop.command("found", name)
            desktop.awaitOnline()
        } else {
            val invite = desktop.command("join", name)
            desktop.awaitOnline()
            sponsor(sponsor, invite)
            await("$name onboarded", 3.minutes) { desktop.command("onboarding") == "COMPLETE" }
        }
        return desktop
    }

    /** Adds a relay to [owner]'s account. */
    fun relay(name: String, owner: Desktop): Relay {
        val relay = Relay(name, run(name, "yapyap-testnet-relay", "run", "--debug"))
        devices += relay
        relay.awaitOnline()
        sponsor(owner, relay.invite())
        await("$name onboarded", 3.minutes) { "onboarding: COMPLETE" in relay.command("status") }
        return relay
    }

    private fun sponsor(sponsor: Desktop, invite: String) {
        val outcome = sponsor.command("sponsor", invite)
        check(outcome.startsWith("Sponsored")) { "${sponsor.name} did not sponsor: $outcome" }
    }

    private fun run(name: String, image: String, vararg arguments: String): String {
        val container = "$id-$name"
        podman(
            "run", "--detach", "--name", container, "--hostname", name, "--network", id,
            "--volume", "${shared.path}:/testnet:ro,z", image, *arguments,
        )
        return container
    }

    /** Writes a line into the merged timeline, between the devices' own. */
    fun note(text: String) {
        println(text)
        notes += "${Instant.now().toString().take(TIMESTAMP_CHARS)}Z ===== $text"
    }

    private val notes = mutableListOf<String>()

    /** Every device's log as its own file, and `timeline.log`: all of their lines in the order they were written. */
    private fun saveLogs() {
        logDirectory.deleteRecursively()
        logDirectory.mkdirs()
        devices.forEach { it.saveLog(logDirectory) }
        val lines = notes.toList() + devices.flatMap { device ->
            File(logDirectory, "${device.name}.log").readLines().filter { TIMESTAMP.containsMatchIn(it) }.map {
                it.substringBefore(' ') + " " + device.name.padEnd(NAME_CHARS) + it.substringAfter(' ')
            }
        }
        File(logDirectory, "timeline.log").writeText(lines.sortedBy { it.substringBefore(' ') }.joinToString("\n"))
        println("Logs: $logDirectory")
    }

    override fun close() {
        runCatching { saveLogs() }.onFailure { println("The logs could not be saved: $it") }
        val containers = devices.map { it.container } + "$id-tor"
        runCatching { podman("rm", "--force", "--ignore", "--volumes", "--time", "0", *containers.toTypedArray()) }
        runCatching { podman("network", "rm", "--force", id) }
        shared.deleteRecursively()
    }

    private companion object {
        /** The authorities and two more: enough for any circuit; the last ones join while devices are set up. */
        const val TOR_RELAYS_NEEDED = 5
        const val NAME_CHARS = 8

        /** `2026-12-23T21:34:30.937`, as the nodes' logs write it. */
        const val TIMESTAMP_CHARS = 23
        val TIMESTAMP = Regex("""^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z """)
    }
}
