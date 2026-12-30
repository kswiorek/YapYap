package org.yapyap.testnet

import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A home's network, which reaches the others only through its router. */
internal class Home(val network: String, private val router: String) {

    /** The router carries nothing any more, while the devices still look connected. */
    fun cutOff() {
        podman("exec", router, "iptables", "-I", "FORWARD", "-j", "DROP")
    }

    /** After [cutOff]. */
    fun reconnect() {
        podman("exec", router, "iptables", "-D", "FORWARD", "-j", "DROP")
    }
}

/**
 * One private network (docs/modules/testnet.md): a Tor network of its own and the devices added to it, on a podman network
 * without a way out. [close] saves every device's log and removes all of it.
 */
internal class Sandbox(label: String) : AutoCloseable {
    private val id = "yapyap-testnet-$label-${ProcessHandle.current().pid()}"
    /** Devices are added from several threads (see [inParallel]). */
    private val devices = CopyOnWriteArrayList<SimulatedDevice>()
    private val shared = Files.createTempDirectory(id).toFile()
    private val logDirectory = File(System.getProperty("testnet.logs"), label)

    /**
     * The first three numbers of the network's addresses. They are ones of the public internet, which the core tells
     * apart; the network has no way out, so nobody's are reached.
     */
    private val prefix: String

    init {
        // The relay runs as a user of its own, which has to read this too.
        shared.setReadable(true, false)
        shared.setExecutable(true, false)
        try {
            prefix = createNetwork()
            startTor()
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    private fun startTor() {
        podman("run", "--detach", "--name", "$id-tor", "--network", id, "yapyap-testnet-tor")
        await("the Tor network", 2.minutes) {
            podman("logs", "$id-tor").lines().count { "Bootstrapped 100%" in it } >= TOR_RELAYS_NEEDED
        }
        File(shared, "client.torrc").writeText(podman("exec", "$id-tor", "cat", "/shared/client.torrc") + "\n")
    }

    /** Creates the network [id] where no other sandbox has one, and returns its [prefix]. */
    private fun createNetwork(): String {
        repeat(NETWORK_ATTEMPTS) { attempt ->
            // The homes take 10 and the second number for theirs (see [home]); podman uses 10.88 and up itself.
            val candidate = "44.${Random.nextInt(1, 88)}.${Random.nextInt(1, 255)}"
            try {
                // The lower half is for the servers, whose addresses are known before they start.
                podman(
                    "network",
                    "create",
                    "--internal",
                    "--subnet",
                    "$candidate.0/24",
                    "--ip-range",
                    "$candidate.128/25",
                    id
                )
                return candidate
            } catch (e: IllegalStateException) {
                if (attempt == NETWORK_ATTEMPTS - 1) throw e
            }
        }
        error("unreachable")
    }

    /** Starts the push services; the devices find them under Google's names, and `push.example` for UnifiedPush. */
    fun pushes(): Pushes {
        val container = "$id-push"
        podman(
            "run", "--detach", "--name", container, "--network", "$id:ip=$prefix.$PUSH_ADDRESS", "--entrypoint", "java",
            "yapyap-testnet-node", "-cp", "/opt/node/lib/*", "org.yapyap.testnet.PushServer", "/opt/push-server.p12",
        )
        servers += container
        await("the push server", 30.seconds) { "listening" in podman("logs", container) }
        return Pushes(container)
    }

    /** Starts the STUN servers the core asks by default. Without them devices find each other only where no router is. */
    fun stun() {
        for (address in STUN_HOSTS.values) startIceServer(address, "stun")
    }

    /** Starts a TURN server for the user and password `testnet` and returns its url. */
    fun turn(): String {
        startIceServer(TURN_ADDRESS, "turn")
        return "turn:$prefix.$TURN_ADDRESS:3478"
    }

    /** Takes the [turn] server away, if one runs: whatever connects afterwards does so directly. */
    fun stopTurn() {
        val container = "$id-turn-$TURN_ADDRESS"
        if (servers.remove(container)) podman("rm", "--force", container)
    }

    private fun startIceServer(address: Int, kind: String) {
        val container = "$id-$kind-$address"
        podman(
            "run", "--detach", "--name", container, "--cap-add", "NET_ADMIN",
            "--network", "$id:ip=$prefix.$address", "--entrypoint", "stun-turn",
            "yapyap-testnet-tor", kind,
        )
        servers += container
        await("the $kind server", 10.seconds) { "Total auth threads" in podman("logs", container) }
    }

    /** Adds a home behind a router of its own, a [symmetric] one if asked (containers/home-router). */
    fun home(name: String, symmetric: Boolean = false): Home {
        val network = "$id-home-$name"
        // As unlikely to be taken as the sandbox's own network, whose numbers it uses.
        val (_, second, third) = prefix.split('.').map { it.toInt() }
        val home = "10.$second.${(third + homes.size) % 256}"
        podman("network", "create", "--internal", "--subnet", "$home.0/24", "--route", "0.0.0.0/0,$home.2", network)
        val router = "$network-router"
        val added = Home(network, router)
        homes += added
        podman(
            "run", "--detach", "--name", router, "--cap-add", "NET_ADMIN", "--sysctl", "net.ipv4.ip_forward=1",
            "--network", id, "--network", "$network:ip=$home.2", "--entrypoint", "home-router",
            "yapyap-testnet-tor", "$home.0/24", if (symmetric) "symmetric" else "ordinary",
        )
        servers += router
        await("$name's router", 10.seconds) { "routing" in podman("logs", router) }
        return added
    }

    /** Takes [device] off its network, as Wi-Fi switched off does. */
    fun disconnect(device: SimulatedDevice) {
        val networks = podman(
            "inspect",
            "--format",
            "{{range \$name, \$_ := .NetworkSettings.Networks}}{{\$name}} {{end}}",
            device.container
        )
        networks.split(' ').filter { it.isNotBlank() }.forEach { podman("network", "disconnect", it, device.container) }
    }

    /** Connects a [disconnect]ed [device] in [home], or right on the internet without one. */
    fun connect(device: SimulatedDevice, home: Home?) {
        podman("network", "connect", home?.network ?: id, device.container)
    }

    /** From its next start on [device] doesn't publish its address: nobody can open a link to it, only it to others. */
    fun hideAddress(device: SimulatedDevice) {
        val settings = File(shared, "${device.name}.torrc")
        settings.writeText("PublishHidServDescriptors 0\n")
        settings.setReadable(true, false)
    }

    private val homes = CopyOnWriteArrayList<Home>()
    private val servers = CopyOnWriteArrayList<String>()

    /** Adds a desktop; without a [sponsor] it founds the network, else it joins as a new account. With a
     *  [home] it is behind that home's router, else right on the internet. With [diskMegabytes] its data is on
     *  a disk of that size, which is emptied when the device stops. An [older] one runs the version that
     *  `-PolderVersion` names. */
    fun desktop(
        name: String,
        sponsor: Desktop? = null,
        home: Home? = null,
        diskMegabytes: Int? = null,
        older: Boolean = false,
    ): Desktop {
        val disk = diskMegabytes?.let { listOf("--tmpfs", "/device/data:rw,size=${it}m") }.orEmpty()
        val start = { newDesktop(name, run(name, nodeImage(older), home?.network ?: id, options = disk)) }
        if (sponsor == null) return found(start)
        val desktop = start()
        val invite = desktop.command("join", name)
        desktop.awaitOnline()
        sponsor(sponsor, invite)
        await("$name onboarded", 3.minutes) { desktop.command("onboarding") == "COMPLETE" }
        return desktop
    }

    private fun newDesktop(name: String, container: String): Desktop {
        val desktop = Desktop(name, container)
        devices += desktop
        await("$name waiting for its setup", 60.seconds) { desktop.command("state") == "SetupRequired" }
        return desktop
    }

    /**
     * Founds the network on the desktop that [start] starts. A new Tor network now and then takes longer than that waits
     * to publish its first address, so both get a second start. The first one's log goes to a directory of its own.
     */
    private fun found(start: () -> Desktop): Desktop {
        val first = start()
        first.command("found", first.name)
        try {
            first.awaitOnline()
            return first
        } catch (e: AssertionError) {
            note("${e.message}: starting the Tor network and ${first.name} again")
        }
        val firstLogs = File("$logDirectory-first-start")
        firstLogs.mkdirs()
        first.saveLog(firstLogs)
        devices -= first
        podman("rm", "--force", "--volumes", "--time", "0", first.container, "$id-tor")
        startTor()
        return start().also {
            it.command("found", it.name)
            it.awaitOnline()
        }
    }

    /**
     * Adds another device to [owner]'s account. It is a desktop too, but one with a push target can stand in for a phone:
     * [SimulatedDevice.close] is Android stopping the app, and [SimulatedDevice.start] a push waking it. An [older] one
     * runs the version that `-PolderVersion` names.
     */
    fun secondDevice(name: String, owner: Desktop, older: Boolean = false): Desktop {
        val device = newDesktop(name, run(name, nodeImage(older), id))
        val invite = device.command("join-device")
        device.awaitOnline()
        sponsor(owner, invite)
        await("$name onboarded", 3.minutes) { device.command("onboarding") == "COMPLETE" }
        return device
    }

    private fun nodeImage(older: Boolean) = if (older) "yapyap-testnet-older-node" else "yapyap-testnet-node"

    /** Updates an older [desktop] to today's version, as its user does: the app closes, and the new one finds its data. */
    fun update(desktop: Desktop) {
        desktop.close()
        val today = "$id-today"
        podman("create", "--name", today, "yapyap-testnet-node")
        try {
            val unpacked = File(shared, "today")
            podman("cp", "$today:/opt/node", unpacked.path)
            podman("cp", "${unpacked.path}/.", "${desktop.container}:/opt/node")
            unpacked.deleteRecursively()
        } finally {
            podman("rm", today)
        }
        desktop.start()
        desktop.awaitOnline()
    }

    /** Makes [one] and [other] friends, which gives them their direct chat (`@` and the other's name). */
    fun befriend(one: Desktop, other: Desktop) {
        await("${one.name} and ${other.name} knowing each other", 2.minutes) {
            other.name in one.command("accounts") && one.name in other.command("accounts")
        }
        one.command("befriend", other.name)
        // Accepts the request, or crosses it when it didn't arrive yet; both make them friends.
        other.command("befriend", one.name)
        await("${one.name} and ${other.name} friends", 1.minutes) {
            other.name in one.command("friends").lines() && one.name in other.command("friends").lines()
        }
    }

    /** Makes a [room] of [owner] with everyone else of [devices], and waits until all of them have it. */
    fun shareRoom(room: String, owner: Desktop, vararg devices: Desktop) {
        // A second device of an account goes by its owner's name, which the room has only once.
        val others = devices.map { it.name.trimEnd('2') }.toSet() - owner.name
        await("${owner.name} knowing $others", 2.minutes) {
            owner.command("accounts").lines().map { it.substringBefore(' ') }.containsAll(others)
        }
        owner.command("create-room", room, *others.toTypedArray())
        devices.forEach { device ->
            await("the room $room at ${device.name}", 3.minutes) { room in device.command("rooms").lines() }
        }
    }

    /**
     * Waits until [one] and [other], alone in a call, hear each other now: a level stays as it was last measured when
     * the connection is lost, so both have to fall silent and be heard again.
     */
    fun awaitSoundBothWays(one: Desktop, other: Desktop, timeout: Duration) {
        val both = listOf(one, other)
        both.forEach { it.command("mute", "true") }
        val silent = await("silence between ${one.name} and ${other.name}", timeout) {
            both.all { device -> device.peersInCall().singleOrNull()?.let { it.connected && !it.audible } == true }
        }
        both.forEach { it.command("mute", "false") }
        val heard = await("${one.name} and ${other.name} hearing each other", timeout) {
            both.all { device -> device.peersInCall().singleOrNull()?.audible == true }
        }
        note("${one.name} and ${other.name} hear each other after ${silent + heard}")
    }

    /** Has [viewer] watch the screen of [sharer] once it knows of it. */
    fun watch(viewer: Desktop, sharer: Desktop) {
        await("${viewer.name} knowing of ${sharer.name}'s screen", 20.seconds) {
            sharer.name in viewer.command("sharing").lines()
        }
        viewer.command("watch", sharer.name)
    }

    /** Waits until the screen of [sharer] arrives at [viewer] in this [height], at a frame rate in [frameRate]. */
    fun awaitPicture(viewer: Desktop, sharer: Desktop, height: Int, frameRate: ClosedFloatingPointRange<Double>) {
        var last: Picture? = null
        try {
            val took = await("${sharer.name}'s screen at ${viewer.name}, $height high at $frameRate fps", 1.minutes) {
                last = viewer.picture(sharer.name)
                last?.let { it.height == height && it.frameRate in frameRate } == true
            }
            note("${viewer.name} sees ${sharer.name}'s screen as $last after $took")
        } catch (e: AssertionError) {
            throw AssertionError("${e.message}; last seen: $last", e)
        }
    }

    /** Adds a relay to [owner]'s account. */
    fun relay(name: String, owner: Desktop): Relay {
        val relay = Relay(name, run(name, "yapyap-testnet-relay", id, arguments = listOf("run", "--debug")))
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

    private fun run(
        name: String,
        image: String,
        network: String,
        options: List<String> = emptyList(),
        arguments: List<String> = emptyList(),
    ): String {
        val container = "$id-$name"
        podman(
            "run", "--detach", "--name", container, "--hostname", name, "--network", network,
            // A file of its own: the system's journal, the default on some systems, drops old lines in a long run.
            "--log-driver", "k8s-file",
            "--volume", "${shared.path}:/testnet:ro,z",
            *PUBLIC_HOSTS.flatMap { (host, address) -> listOf("--add-host", "$host:$prefix.$address") }.toTypedArray(),
            *options.toTypedArray(), image, *arguments.toTypedArray(),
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
        val containers = devices.map { it.container } + servers + "$id-tor"
        runCatching { podman("rm", "--force", "--ignore", "--volumes", "--time", "0", *containers.toTypedArray()) }
        runCatching { podman("network", "rm", "--force", *homes.map { it.network }.toTypedArray(), id) }
        shared.deleteRecursively()
    }

    private companion object {
        /** The authorities and two more: enough for any circuit; the last ones join while devices are set up. */
        const val TOR_RELAYS_NEEDED = 5
        const val NAME_CHARS = 10
        const val NETWORK_ATTEMPTS = 5

        const val PUSH_ADDRESS = 10
        const val TURN_ADDRESS = 13

        /** The STUN servers of the core's defaults, each at an address of its own: that shows a symmetric router. */
        val STUN_HOSTS = mapOf("stun.l.google.com" to 11, "stun1.l.google.com" to 12)
        val PUBLIC_HOSTS =
            STUN_HOSTS + listOf(
                "fcm.googleapis.com",
                "oauth2.googleapis.com",
                "push.example"
            ).associateWith { PUSH_ADDRESS }

        /** `2026-12-23T21:34:30.937`, as the nodes' logs write it. */
        const val TIMESTAMP_CHARS = 23
        val TIMESTAMP = Regex("""^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z """)
    }
}
