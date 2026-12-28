package org.yapyap.headless

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/** The add-on's `run.sh` on options as an owner fills them in. Needs `sh` and `jq`, and is skipped without them. */
class HomeAssistantAddOnTest {
    private val data = Files.createTempDirectory("yapyap-addon").toFile()
    private val runnable = System.getenv("PATH").orEmpty().split(File.pathSeparator)
        .let { path -> listOf("sh", "jq").all { tool -> path.any { File(it, tool).canExecute() } } }

    private val turn = """"turn_address":" relay.example ","turn_username":"user","turn_password":"p\"w'\\d""""
    private val turnTable = """
        [iceServer]
        urls = ["stun:relay.example:3478","turn:relay.example:3478","turn:relay.example:3478?transport=tcp"]
        username = "user"
        credential = "p\"w'\\d"
    """.trimIndent() + "\n"

    private val googleServices = """{"project_info":{"project_number":42,"project_id":"my-project"},"client":[
        {"client_info":{"mobilesdk_app_id":"other","android_client_info":{"package_name":"com.other"}},
         "api_key":[{"current_key":"other"}]},
        {"client_info":{"mobilesdk_app_id":"1:42:android:abc","android_client_info":{"package_name":"org.yapyap"}},
         "api_key":[{"current_key":"AIza"}]}]}"""
    private val key = """{"type":"service_account","project_id":"my-project","client_email":"a@b.example",
        "token_uri":"https://oauth2.example/token",
        "private_key":"-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n"}"""

    @AfterTest
    fun cleanUp() {
        data.deleteRecursively()
    }

    private fun quoted(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

    private fun firebase(services: String = googleServices, account: String = key) =
        """"firebase_google_services":${quoted(services)},"firebase_service_account":${quoted(account)}"""

    /** Runs the script with [options], without the relay: what it printed, and the services file it wrote. */
    private fun run(vararg options: String): Pair<String, String> {
        File(data, "options.json").writeText(options.joinToString(",", "{", "}"))
        val script = File("packaging/home-assistant/yapyap_relay/run.sh").readText()
            .replace("/data/", "${data.path}/")
            .replace(Regex("(?m)^exec yapyap-relay .*$"), "exit 0")
        val process = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
        val printed = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), printed)
        return printed to File(data, "relay/services.toml").readText()
    }

    @Test
    fun options_complete_writeBothServices() {
        assumeTrue("needs sh and jq", runnable)
        val (printed, services) = run(turn, firebase())

        assertEquals("", printed)
        assertTrue(services.startsWith(turnTable), services)
        val gateway = services.removePrefix(turnTable).lines()
        assertEquals(
            listOf(
                "[pushGateway]",
                "projectId = \"my-project\"",
                "applicationId = \"1:42:android:abc\"",
                "apiKey = \"AIza\"",
                "senderId = \"42\"",
                "serviceAccount = ${quoted(key)}",
                "",
            ),
            gateway,
        )
    }

    @Test
    fun options_none_offerNothingAndSayNothing() {
        assumeTrue("needs sh and jq", runnable)
        assertEquals("" to "", run())
        assertEquals("" to "", run(""""turn_address":"","firebase_google_services":null"""))
    }

    @Test
    fun options_wrongFirebase_isSaid_andLeavesTheTurnServer() {
        assumeTrue("needs sh and jq", runnable)
        val wrong = mapOf(
            firebase(services = """{"project_info":"x"}""") to "firebase_google_services",
            firebase(services = """{"client":["x"]}""") to "firebase_google_services",
            firebase(services = "") to "firebase_google_services",
            firebase(services = key) to "firebase_google_services",
            firebase(account = "") to "firebase_service_account",
            firebase(account = googleServices) to "firebase_service_account",
            firebase(account = key.dropLast(30)) to "firebase_service_account",
            firebase(account = key.replace("AAAA", "").replace("-----END PRIVATE KEY-----", "")) to "firebase_service_account",
        )
        for ((options, named) in wrong) {
            val (printed, services) = run(turn, options)
            assertEquals(turnTable, services, options)
            assertTrue(printed.startsWith("Firebase is not set up: $named ") && printed.lines().size == 2, printed)
        }
    }

    @Test
    fun options_wrongTurnServer_isSaid_andLeavesFirebase() {
        assumeTrue("needs sh and jq", runnable)
        val wrong = mapOf(
            turn.replace("relay.example", "relay.example:99999") to "the port in turn_address",
            turn.replace("relay.example", "relay.example:0") to "the port in turn_address",
            turn.replace("relay.example", "relay.example.") to "turn_address",
            turn.replace("\"user\"", "\"\"") to "it needs turn_username and turn_password",
            turn.replace("\"user\"", "\"${"u".repeat(300)}\"") to "turn_username or turn_password is longer",
        )
        for ((options, named) in wrong) {
            val (printed, services) = run(options, firebase())
            assertTrue(services.startsWith("[pushGateway]"), options)
            assertTrue(printed.startsWith("The TURN server is not offered: $named"), printed)
        }
    }
}
