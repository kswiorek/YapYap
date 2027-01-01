package org.yapyap.orchestrator.store

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.databaseDispatcher
import org.yapyap.protocol.GenesisHash

/** The genesis of the network this device belongs to; null until it is known. Written by the global projector only. */
internal interface NetworkGenesisStore {
    suspend fun pinned(): GenesisHash?
    suspend fun pin(genesis: GenesisHash)
}

internal class DefaultNetworkGenesisStore(
    private val database: YapYapDatabase,
    private val dbDispatcher: CoroutineDispatcher = databaseDispatcher,
) : NetworkGenesisStore {
    override suspend fun pinned(): GenesisHash? = withContext(dbDispatcher) {
        database.genesisQueries.selectHash().executeAsOneOrNull()?.let(::GenesisHash)
    }

    override suspend fun pin(genesis: GenesisHash): Unit = withContext(dbDispatcher) {
        database.genesisQueries.upsertHash(genesis.bytes)
    }
}
