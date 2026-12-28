package org.yapyap.wiring

import kotlinx.coroutines.CoroutineScope
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.yapyap.crypto.store.DefaultKeyStore
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.logUncaughtExceptions
import org.yapyap.orchestrator.DefaultOrchestrator
import org.yapyap.orchestrator.boot.BootConfig
import org.yapyap.orchestrator.boot.DATA_DIR_LOCK_FILE
import org.yapyap.orchestrator.boot.LocalStoreReset
import org.yapyap.orchestrator.boot.NodeAssembler
import org.yapyap.orchestrator.boot.Vault

/** The composition root: builds a node's [VaultGraph] and, through it, its [NodeGraph]. */
internal class DefaultNodeAssembler(
    dataDirectory: Path,
    private val bootConfig: BootConfig,
    private val platform: Platform,
    private val loopback: LoopbackTransport,
) : NodeAssembler {
    private val layout = DataLayout(dataDirectory)

    override fun prepareDataDirectory() {
        SystemFileSystem.createDirectories(layout.dataDirectory)
        SystemFileSystem.createDirectories(layout.torStateRoot)
        SystemFileSystem.createDirectories(layout.logDirectory)
        SystemFileSystem.createDirectories(layout.fileStoreDirectory)
        SystemFileSystem.createDirectories(layout.fileIncomingDirectory)
        AppLog.init(platform.logger(layout.logDirectory))
        platform.processEnds(layout.logDirectory).forEach(::logProcessEnd)
    }

    private fun logProcessEnd(end: ProcessEnd) {
        AppLog.warn(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.PROCESS_ENDED,
            message = "An earlier run ended: ${end.reason}" + end.trace?.let { "\n$it\n" }.orEmpty(),
            fields = mapOf("at" to end.at) + end.details,
        )
    }

    override suspend fun openVault(scope: CoroutineScope): Vault =
        VaultGraph.open(layout, bootConfig, platform, loopback, scope)

    override fun storeReset(vault: Vault?, keepOwnerFiles: Boolean): LocalStoreReset {
        val ownerFiles = setOf(layout.userSettingsFile.name, layout.servicesFile.name)
        val graph = vault as VaultGraph?
        return LocalStoreReset(
            dataDirectory = layout.dataDirectory,
            // Without an open vault, a fresh store on the same keyring is equivalent for the
            // wipe (service-scoped well-known slots).
            keyStore = graph?.keyStore ?: DefaultKeyStore(platform.keyringSessionFactory),
            closeDatabase = { graph?.close() },
            collectKeySlots = { graph?.prekeySlots().orEmpty() },
            keepFileNames = setOf(DATA_DIR_LOCK_FILE) + if (keepOwnerFiles) ownerFiles else emptySet(),
        )
    }
}

/** Builds an orchestrator for [dataDirectory] on [platform], with [loopback] stand-ins for the chosen transports. */
internal fun createOrchestrator(
    dataDirectory: Path,
    bootConfig: BootConfig,
    platform: Platform,
    loopback: LoopbackTransport = LoopbackTransport.NONE,
): DefaultOrchestrator {
    logUncaughtExceptions()
    return DefaultOrchestrator(
        dataDirectory,
        bootConfig,
        DefaultNodeAssembler(dataDirectory, bootConfig, platform, loopback),
    )
}
