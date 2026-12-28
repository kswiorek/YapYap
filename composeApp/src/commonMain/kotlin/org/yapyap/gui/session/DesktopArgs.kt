package org.yapyap.gui.session

import org.yapyap.wiring.LoopbackTransport

/**
 * Desktop CLI for two-instance local dev. All flags are optional; unset means
 * production behavior (real backends, legacy keyring, resolved data dir).
 *
 * - `--native-titlebar` forces the OS window frame (native caption buttons)
 *   instead of the custom in-app title bar. Opt-in escape hatch only; the
 *   custom bar is used on every OS by default.
 *
 * - `--hidden` starts without showing the window, in the tray, as the start with the computer does. A desktop without
 *   a tray gets the window.
 * - `--standalone` goes without the tray icon and without looking for an app that runs on the data directory already,
 *   and closing the window quits. For running several sessions side by side while debugging.
 *
 * Unknown flags and missing values fail fast with [DESKTOP_ARGS_USAGE].
 */
data class DesktopArgs(
    val dataDir: String? = null,
    val loopback: LoopbackTransport = LoopbackTransport.NONE,
    val keyringNamespace: String? = null,
    val nativeTitlebar: Boolean = false,
    val hidden: Boolean = false,
    val standalone: Boolean = false,
)

/** The flag of [DesktopArgs.hidden], which the start with the computer passes. */
const val HIDDEN_FLAG: String = "--hidden"

const val DESKTOP_ARGS_USAGE: String =
    "Usage: YapYap [--data-dir <path>] [--loopback] [--keyring-ns <name>] [--native-titlebar]\n" +
        "              [--hidden | --standalone]\n" +
        "  Two-instance local dev, e.g.:\n" +
        "    YapYap --data-dir .yapyap-dev-a --loopback --keyring-ns dev-a --standalone"

fun parseDesktopArgs(args: Array<String>): DesktopArgs {
    var dataDir: String? = null
    var loopback = LoopbackTransport.NONE
    var keyringNamespace: String? = null
    var nativeTitlebar = false
    var hidden = false
    var standalone = false
    var i = 0

    fun requireNoValue(flag: String, inline: String?) {
        require(inline == null) { "$flag takes no value\n\n$DESKTOP_ARGS_USAGE" }
    }

    fun nextValue(flag: String): String {
        i++
        val value = args.getOrNull(i)?.takeIf { !it.startsWith("--") }
            ?: throw IllegalArgumentException("Missing value for $flag\n\n$DESKTOP_ARGS_USAGE")
        require(value.isNotBlank()) { "Blank value for $flag\n\n$DESKTOP_ARGS_USAGE" }
        return value
    }

    while (i < args.size) {
        val raw = args[i]
        val flag = raw.substringBefore('=')
        val inline = raw.substringAfter('=', missingDelimiterValue = "").ifEmpty { null }
        when (flag) {
            "--data-dir" -> {
                val value = inline ?: nextValue(flag)
                require(value.isNotBlank()) { "Blank value for $flag\n\n$DESKTOP_ARGS_USAGE" }
                dataDir = value
            }
            "--keyring-ns" -> {
                val value = inline ?: nextValue(flag)
                require(value.isNotBlank()) { "Blank value for $flag\n\n$DESKTOP_ARGS_USAGE" }
                keyringNamespace = value
            }
            "--loopback" -> {
                requireNoValue(flag, inline)
                loopback = LoopbackTransport.TOR
            }
            "--native-titlebar" -> {
                requireNoValue(flag, inline)
                nativeTitlebar = true
            }
            HIDDEN_FLAG -> {
                requireNoValue(flag, inline)
                hidden = true
            }
            "--standalone" -> {
                requireNoValue(flag, inline)
                standalone = true
            }
            else -> throw IllegalArgumentException("Unknown argument: $raw\n\n$DESKTOP_ARGS_USAGE")
        }
        i++
    }
    require(!(hidden && standalone)) { "--hidden needs the tray, which --standalone goes without\n\n$DESKTOP_ARGS_USAGE" }
    return DesktopArgs(
        dataDir = dataDir,
        loopback = loopback,
        keyringNamespace = keyringNamespace,
        nativeTitlebar = nativeTitlebar,
        hidden = hidden,
        standalone = standalone,
    )
}
