package org.yapyap.testnet

import java.io.File

/** Runs `podman` with [args] and returns what it printed; throws with its error output when it fails. */
internal fun podman(vararg args: String): String {
    val process = ProcessBuilder("podman", *args).redirectInput(ProcessBuilder.Redirect.from(DEV_NULL)).start()
    var errors = ""
    val errorReader = Thread { errors = process.errorStream.readBytes().decodeToString() }.apply { start() }
    val output = process.inputStream.readBytes().decodeToString()
    val exitCode = process.waitFor()
    errorReader.join()
    check(exitCode == 0) { "podman ${args.joinToString(" ")} failed ($exitCode): $errors$output" }
    return output.trimEnd('\n')
}

private val DEV_NULL = File("/dev/null")
