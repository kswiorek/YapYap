package org.yapyap.headless

import java.nio.file.Path

/** Where a relay keeps its state: the data directory and, outside it, the key file (docs/modules/headless/plan.md §6). */
internal data class RelayPaths(val dataDirectory: Path, val keyFile: Path) {
    val controlSocket: Path get() = dataDirectory.resolve(CONTROL_SOCKET_NAME)

    companion object {
        const val CONTROL_SOCKET_NAME = "control.sock"
        val DEFAULT = RelayPaths(Path.of("/var/lib/yapyap/data"), Path.of("/var/lib/yapyap-keys/keyring"))
    }
}

/** One invocation of `yapyap-relay`: `run` is the node; every other verb is a client of its control socket. */
internal sealed interface RelayCommand {
    val paths: RelayPaths

    data class Run(override val paths: RelayPaths, val debugLog: Boolean) : RelayCommand

    /** A verb sent to the running node: `invite`, `status`, `stop` or `reset`. */
    data class Control(override val paths: RelayPaths, val verb: ControlVerb) : RelayCommand
}

internal enum class ControlVerb(val word: String) {
    INVITE("invite"),
    STATUS("status"),
    STOP("stop"),
    RESET("reset");

    companion object {
        fun of(word: String): ControlVerb? = entries.firstOrNull { it.word == word }
    }
}

internal const val RELAY_USAGE = """Usage: yapyap-relay <verb> [options]
  run [--debug]   run the relay node in the foreground
  invite          print the onboarding invite (QR and text) while setup is pending
  status          print the node's state
  stop            stop the node
  reset --yes     wipe the node's data, settings, services and keys; it waits for setup again
Options:
  --data-dir DIR  data directory (default /var/lib/yapyap/data)
  --key-file FILE key file, outside the data directory (default /var/lib/yapyap-keys/keyring)
Settings live in DIR/userSettings.toml, and the services it offers the network in DIR/services.toml."""

/** Parses [args]; throws [IllegalArgumentException] with the reason on anything it does not take. */
internal fun parseRelayArgs(args: List<String>): RelayCommand {
    require(args.isNotEmpty()) { "No verb given" }
    var dataDirectory = RelayPaths.DEFAULT.dataDirectory
    var keyFile = RelayPaths.DEFAULT.keyFile
    var debug = false
    var yes = false
    val verb = args.first()
    var i = 1
    while (i < args.size) {
        when (val arg = args[i]) {
            "--data-dir" -> dataDirectory = Path.of(requireNotNull(args.getOrNull(++i)) { "--data-dir needs a value" })
            "--key-file" -> keyFile = Path.of(requireNotNull(args.getOrNull(++i)) { "--key-file needs a value" })
            "--debug" -> debug = true
            "--yes" -> yes = true
            else -> throw IllegalArgumentException("Unknown option $arg")
        }
        i++
    }
    val paths = RelayPaths(dataDirectory.toAbsolutePath(), keyFile.toAbsolutePath())
    if (verb == "run") return RelayCommand.Run(paths, debug)
    require(!debug) { "--debug applies to run only" }
    val control = ControlVerb.of(verb) ?: throw IllegalArgumentException("Unknown verb $verb")
    require(control != ControlVerb.RESET || yes) { "reset wipes the relay: confirm with --yes" }
    require(control == ControlVerb.RESET || !yes) { "--yes applies to reset only" }
    return RelayCommand.Control(paths, control)
}
