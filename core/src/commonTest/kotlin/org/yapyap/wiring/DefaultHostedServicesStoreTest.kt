package org.yapyap.wiring

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.config.ConfigFileWatcher
import org.yapyap.logging.AppLog
import org.yapyap.logging.AppLogger
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.NoopAppLogger
import org.yapyap.orchestrator.hosting.HostedPushGateway
import org.yapyap.orchestrator.hosting.HostedServices
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.testfixtures.TempDirs
import org.yapyap.testfixtures.TestFiles
import org.yapyap.transport.push.serviceAccountJson
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DefaultHostedServicesStoreTest {

    private val dirs = TempDirs()
    private val file = Path(dirs.create("yapyap-services"), "services.toml")
    private val edits = Channel<Unit>(Channel.UNLIMITED)

    private val turn = DeviceService.IceServer(listOf("turn:relay.example:3478", "stun:relay.example"), "user", "secret")
    private val stun = DeviceService.IceServer(listOf("stun:relay.example"), null, null)
    private val fcm = FcmClientConfig("my-project", "1:42:android:abc", "AIza-public", "42")

    @AfterTest
    fun cleanUp() = dirs.deleteAll()

    private fun store() = DefaultHostedServicesStore(
        file,
        object : ConfigFileWatcher {
            override fun changes(): Flow<Unit> = edits.receiveAsFlow().onStart { emit(Unit) }
        },
    )

    private fun TestScope.started(): DefaultHostedServicesStore = store().also { it.start(backgroundScope) }

    /** The push gateway's table as an owner writes it, with the key file pasted between TOML's literal quotes. */
    private fun gatewayTable(key: String, extra: String = ""): String = """
        |[pushGateway]
        |projectId = "my-project"
        |applicationId = "1:42:android:abc"
        |apiKey = "AIza-public"
        |senderId = "42"
        |$extra
        |serviceAccount = '''
        |$key
        |'''
    """.trimMargin()

    @Test
    fun start_fileWrittenByHand_isRead() = runTest {
        val key = serviceAccountJson()
        TestFiles.writeText(
            file,
            """
            |# The TURN server beside this relay
            |[iceServer]
            |urls = ["turn:relay.example:3478", "stun:relay.example"]
            |username = "user"
            |credential = "secret"
            |
            |${gatewayTable(key)}
            """.trimMargin(),
        )

        val store = started()

        store.services.first { it != null }
        assertEquals(HostedServices(turn, HostedPushGateway(fcm, key)), store.services.value)
    }

    @Test
    fun start_noFile_meansNoServices() = runTest {
        val store = started()

        store.services.first { it != null }
        assertEquals(HostedServices(), store.services.value)
    }

    @Test
    fun update_whatItWrites_isReadBack() = runTest {
        val services = HostedServices(turn, HostedPushGateway(fcm, serviceAccountJson()))
        assertTrue(store().update { services })

        val reread = started()
        reread.services.first { it != null }
        assertEquals(services, reread.services.value)

        // A server without credentials leaves them out.
        reread.update { HostedServices(iceServer = stun) }
        assertFalse("username" in TestFiles.readText(file) || "pushGateway" in TestFiles.readText(file))
        assertTrue(reread.update { it })
        assertEquals(HostedServices(iceServer = stun), reread.services.value)
    }

    @Test
    fun update_afterAnEditTheWatcherHasNotReported_keepsTheEdit() = runTest {
        val store = started()
        store.services.first { it != null }
        TestFiles.writeText(file, "[iceServer]\nurls = [\"stun:relay.example\"]")
        val gateway = HostedPushGateway(fcm, serviceAccountJson())

        store.update { it.copy(pushGateway = gateway) }

        assertEquals(HostedServices(stun, gateway), store.services.value)
    }

    @Test
    fun edit_thatCantBeRead_keepsTheLastServices_andRefusesUpdates() = runTest {
        TestFiles.writeText(file, "[iceServer]\nurls = [\"stun:relay.example\"]")
        val store = started()
        store.services.first { it != null }

        TestFiles.writeText(file, "[iceServer\nurls = []")
        edits.send(Unit)
        assertFalse(store.update { HostedServices() })
        assertFalse(store.fileReadable.value)
        assertEquals("[iceServer\nurls = []", TestFiles.readText(file))
        assertEquals(HostedServices(iceServer = stun), store.services.value)

        TestFiles.writeText(file, "")
        edits.send(Unit)
        store.services.first { it == HostedServices() }
        assertTrue(store.fileReadable.value)
    }

    @Test
    fun edit_stillBeingCopied_takesNoServiceDown() = runTest {
        val whole = "[iceServer]\nurls = [\"stun:relay.example\"]"
        TestFiles.writeText(file, whole)
        val store = started()
        val seen = mutableListOf<HostedServices?>()
        backgroundScope.launch { store.services.collect { seen += it } }
        store.services.first { it != null }

        TestFiles.writeText(file, "")
        edits.send(Unit)
        delay(500.milliseconds)
        TestFiles.writeText(file, whole)
        edits.send(Unit)
        delay(10.seconds)

        assertTrue(HostedServices() !in seen)
        assertEquals(HostedServices(iceServer = stun), store.services.value)
    }

    @Test
    fun start_anyMistake_readsNothing_andLogsNoSecret() = runTest {
        val key = serviceAccountJson()
        val logged = mutableListOf<String>()
        AppLog.init(object : AppLogger by NoopAppLogger {
            override fun error(
                component: LogComponent,
                event: LogEvent,
                message: String,
                throwable: Throwable?,
                fields: Map<String, Any?>,
            ) {
                logged += "$message ${throwable?.stackTraceToString()} $fields"
            }
        })
        val mistakes = listOf(
            "[iceServer]\nurls = [\"turn:relay.example:3478\"]\nusername = \"user\"",
            "[iceServer]\nurls = [\"https://relay.example\"]",
            "[iceServer]\nurls = [\"stun:relay.example\"]\npassword = \"TOP-SECRET\"",
            "[iceServer]\nurls = [\"stun:relay.example\"]\nusername = \"user\"\ncredential = \"TOP-SECRET",
            gatewayTable(key).lines().filterNot { it.startsWith("senderId") }.joinToString("\n"),
            gatewayTable(key, extra = "other = \"TOP-SECRET\""),
            gatewayTable(key.replace("private_key\"", "private_kex\"")),
            gatewayTable(key).replace("'''", "\""),
            "[somethingNew]\na = 1",
            "[iceServer]\nurls = [\"stun:relay.example\"]\ncredential = \"TOP-SECRET\\u12\"",
        )
        try {
            for (mistake in mistakes) {
                TestFiles.writeText(file, mistake)
                val store = store()
                assertFalse(store.update { it }, mistake.lines().first())
                assertNull(store.services.value)
            }
        } finally {
            AppLog.reset()
        }

        assertEquals(mistakes.size, logged.size)
        val pem = key.substringAfter("PRIVATE KEY-----").take(30)
        assertTrue(logged.none { "TOP-SECRET" in it || pem in it })
    }
}
