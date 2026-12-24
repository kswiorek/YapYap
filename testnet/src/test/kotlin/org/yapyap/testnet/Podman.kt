package org.yapyap.testnet

/** Runs `podman` with [args] and returns what it printed; throws with its error output when it fails. */
internal fun podman(vararg args: String): String = podmanWithInput("", *args)

/** [podman] with [input] on its standard input. */
internal fun podmanWithInput(input: String, vararg args: String): String {
    val process = ProcessBuilder("podman", *args).start()
    process.outputStream.use { it.write(input.encodeToByteArray()) }
    var errors = ""
    val errorReader = Thread { errors = process.errorStream.readBytes().decodeToString() }.apply { start() }
    val output = process.inputStream.readBytes().decodeToString()
    val exitCode = process.waitFor()
    errorReader.join()
    check(exitCode == 0) { "podman ${args.joinToString(" ")} failed ($exitCode): $errors$output" }
    return output.trimEnd('\n')
}
