package org.yapyap.wiring

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import net.peanuuutz.tomlkt.Toml
import org.yapyap.config.ConfigFileWatcher
import org.yapyap.config.logConfigReadError
import org.yapyap.config.readConfigFile
import org.yapyap.config.replaceConfigFile
import org.yapyap.orchestrator.hosting.HostedPushGateway
import org.yapyap.orchestrator.hosting.HostedServices
import org.yapyap.orchestrator.hosting.HostedServicesStore
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.transport.push.FcmServiceAccount
import kotlin.time.Duration.Companion.seconds

/**
 * [HostedServicesStore] over [file], `services.toml`: a table per service, read whenever [watcher] reports it, at start
 * included.
 *
 * The file counts only as a whole. A mistake anywhere, such as an unknown name, a missing value or a key that isn't
 * Google's, is logged and changes nothing. A file cut off while it is copied may be free of mistakes and just lack a
 * service, so it is taken only once two reads [SETTLE] apart agree.
 */
internal class DefaultHostedServicesStore(
    private val file: Path,
    private val watcher: ConfigFileWatcher,
) : HostedServicesStore {
    private val _services = MutableStateFlow<HostedServices?>(null)
    override val services: StateFlow<HostedServices?> = _services.asStateFlow()

    private val _fileReadable = MutableStateFlow(true)
    override val fileReadable: StateFlow<Boolean> = _fileReadable.asStateFlow()

    /** One reader or writer of the file at a time. */
    private val lock = Mutex()

    fun start(scope: CoroutineScope): Job = scope.launch {
        watcher.changes().collect {
            lock.withLock {
                reading { settledText() }?.let { _services.value = it }
            }
        }
    }

    override suspend fun update(change: (HostedServices) -> HostedServices): Boolean = lock.withLock {
        val read = reading { text() } ?: return@withLock false
        // An edit nobody has reported yet: it may still be under way.
        val current = if (read == _services.value) read else reading { settledText() } ?: return@withLock false
        val next = change(current)
        if (next != current) withContext(Dispatchers.IO) { replaceConfigFile(file, encode(next)) }
        _services.value = next
        true
    }

    private suspend fun text(): String = withContext(Dispatchers.IO) { readConfigFile(file).orEmpty() }

    private suspend fun settledText(): String {
        var last = text()
        while (true) {
            delay(SETTLE)
            val next = text()
            if (next == last) return next
            last = next
        }
    }

    /** What the text that [read] returns says, or null when it can't be read. */
    private suspend fun reading(read: suspend () -> String): HostedServices? {
        val services = try {
            parse(read())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logConfigReadError(file, e)
            null
        }
        _fileReadable.value = services != null
        return services
    }

    /** Throws with a message that quotes no value: some are secrets, and it is logged. */
    private suspend fun parse(text: String): HostedServices {
        val content = try {
            TOML.decodeFromString(ServicesToml.serializer(), text)
        } catch (e: SerializationException) {
            throw e
        } catch (_: IllegalArgumentException) {
            // The parser's message has the whole value in it.
            throw IllegalArgumentException("a value in double quotes ends in the middle of a \\ escape")
        }
        return HostedServices(
            iceServer = content.iceServer?.let { hostedIceServer(it) },
            pushGateway = content.pushGateway?.let { hostedPushGateway(it) },
        )
    }

    private fun hostedIceServer(table: IceServerToml): DeviceService.IceServer {
        val server = DeviceService.IceServer(table.urls, table.username, table.credential)
        require(server.usable) {
            "iceServer: a url is malformed, or a TURN server has no username or no credential"
        }
        return server
    }

    private suspend fun hostedPushGateway(table: PushGatewayToml): HostedPushGateway {
        val key = table.serviceAccount.trim()
        FcmServiceAccount.parse(key)
        return HostedPushGateway(
            FcmClientConfig(table.projectId, table.applicationId, table.apiKey, table.senderId),
            key,
        )
    }

    private fun encode(services: HostedServices): String = TOML.encodeToString(
        ServicesToml.serializer(),
        ServicesToml(
            iceServer = services.iceServer?.let { IceServerToml(it.urls, it.username, it.credential) },
            pushGateway = services.pushGateway?.let {
                PushGatewayToml(
                    projectId = it.fcm.projectId,
                    applicationId = it.fcm.applicationId,
                    apiKey = it.fcm.apiKey,
                    senderId = it.fcm.gcmSenderId,
                    serviceAccount = it.serviceAccountJson,
                )
            },
        ),
    )

    // The file's tables; a property's name is the key in the file.

    @Serializable
    private class ServicesToml(val iceServer: IceServerToml? = null, val pushGateway: PushGatewayToml? = null)

    @Serializable
    private class IceServerToml(val urls: List<String>, val username: String? = null, val credential: String? = null)

    @Serializable
    private class PushGatewayToml(
        val projectId: String,
        val applicationId: String,
        val apiKey: String,
        val senderId: String,
        val serviceAccount: String,
    )

    private companion object {
        /** How long the file must stay the same to be taken as whole. */
        val SETTLE = 1.seconds

        val TOML = Toml {
            ignoreUnknownKeys = false
            explicitNulls = false
        }
    }
}
