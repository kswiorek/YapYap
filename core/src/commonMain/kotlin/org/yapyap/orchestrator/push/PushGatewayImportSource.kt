package org.yapyap.orchestrator.push

/**
 * The one-time push gateway import a node without a GUI is set up with: a file in its data directory, read at start
 * (docs/mobile/push-notifications.md, P5). The file format is the composition root's, which implements this port.
 */
internal interface PushGatewayImportSource {
    /**
     * The import waiting at start: [PushGatewayImportRead.None] when there is no file, [PushGatewayImportRead.Invalid]
     * when it can't be applied as written. Throws when the service-account key file it names can't be read.
     */
    suspend fun read(): PushGatewayImportRead

    /** Deletes the import file, and the service-account key file it named, once the change is applied. */
    suspend fun remove()
}
