package org.yapyap.wiring

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import org.yapyap.config.JvmConfigFileWatcher
import org.yapyap.orchestrator.hosting.HostedServices
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.testfixtures.TempDirs
import org.yapyap.testfixtures.TestFiles
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What the services file needs from the desktop's file system: its watcher and its permissions. */
class DefaultHostedServicesStoreJvmTest {

    private val dirs = TempDirs()
    private val dir = dirs.create("yapyap-services")
    private val file = Path(dir, "services.toml")

    private val stun = DeviceService.IceServer(listOf("stun:relay.example"), null, null)

    @AfterTest
    fun cleanUp() = dirs.deleteAll()

    @Test
    fun update_whatItWrites_mayBeReadByTheOwnerAlone() = runBlocking {
        val store = DefaultHostedServicesStore(file, JvmConfigFileWatcher(file))
        assertTrue(store.update { HostedServices(iceServer = stun) })
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            val permissions = Files.getPosixFilePermissions(java.nio.file.Path.of(file.toString()))
            assertEquals("rw-------", PosixFilePermissions.toString(permissions))
        }
    }

    @Test
    fun start_withTheSystemsWatcher_seesAnEditAndAReplacement() = runBlocking {
        val store = DefaultHostedServicesStore(file, JvmConfigFileWatcher(file))
        val watching = store.start(this)
        withTimeout(20.seconds) {
            store.services.first { it == HostedServices() }
            TestFiles.writeText(file, "[iceServer]\nurls = [\"stun:relay.example\"]")
            store.services.first { it == HostedServices(iceServer = stun) }

            val other = Path(dir, "other.toml").also { TestFiles.writeText(it, "") }
            Files.move(
                java.nio.file.Path.of(other.toString()),
                java.nio.file.Path.of(file.toString()),
                StandardCopyOption.REPLACE_EXISTING,
            )
            store.services.first { it == HostedServices() }
        }
        watching.cancel()
    }
}
