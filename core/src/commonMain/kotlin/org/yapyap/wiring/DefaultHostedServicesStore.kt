package org.yapyap.wiring

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.files.Path
import kotlinx.serialization.Serializable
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

/**
 * [HostedServicesStore] over [file], `services.toml`: a table per service, read at start and whenever [watcher] reports
 * an edit.
 *
 * The file counts only as a whole. A mistake anywhere, such as an unknown name, a missing value or a key that isn't
 * Google's, is logged and changes nothing, so half an edit never takes a service down.
 */
internal class DefaultHostedServicesStore(
    private val file: Path,
    private val watcher: ConfigFileWatcher,
) : HostedServicesStore {
    private val _services = MutableStateFlow<HostedServices?>(null)
    override val services: StateFlow<HostedServices?> = _services.asStateFlow()

    /** One reader or writer of the file at a time. */
    private val lock = Mutex()

    fun start(scope: CoroutineScope): Job = scope.launch {
        reload()
        watcher.changes().collect { reload() }
    }

    override suspend fun update(change: (HostedServices) -> HostedServices): Boolean = lock.withLock {
        val current = read() ?: return@withLock false
        val next = change(current)
        if (next != current) replaceConfigFile(file, encode(next))
        _services.value = next
        true
    }

    private suspend fun reload() = lock.withLock {
        read()?.let { _services.value = it }
    }

    /** What the file holds, or null when it can't be read. Neither the parser's messages nor ours quote a value. */
    private suspend fun read(): HostedServices? = try {
        val content = TOML.decodeFromString(ServicesToml.serializer(), readConfigFile(file).orEmpty())
        HostedServices(
            iceServer = content.iceServer?.let { hostedIceServer(it) },
            pushGateway = content.pushGateway?.let { hostedPushGateway(it) },
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logConfigReadError(file, e)
        null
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
        val TOML = Toml {
            ignoreUnknownKeys = false
            explicitNulls = false
        }
    }
}
