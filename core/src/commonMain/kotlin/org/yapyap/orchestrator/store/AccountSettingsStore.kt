package org.yapyap.orchestrator.store

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.databaseDispatcher
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.envelopes.AccountSetting

/** The local account's private settings, as the fold of its self room committed them. */
internal interface AccountSettingsReader {
    suspend fun all(): List<AccountSetting>
}

internal class DefaultAccountSettingsStore(
    private val database: YapYapDatabase,
    private val dbDispatcher: CoroutineDispatcher = databaseDispatcher,
) : AccountSettingsReader {
    override suspend fun all(): List<AccountSetting> = withContext(dbDispatcher) {
        database.accountSettingsQueries.selectAll().executeAsList().map { AccountSetting.read(ByteReader(it)) }
    }

    /** Puts [settings] in place of all that is stored; on the calling database thread, in the caller's transaction. */
    fun replaceNow(settings: List<AccountSetting>) {
        database.transaction {
            database.accountSettingsQueries.deleteAll()
            for (setting in settings) {
                // One without a key says nothing to this version; the log keeps it for one that knows its kind.
                val key = setting.key ?: continue
                database.accountSettingsQueries.insert(key, ByteWriter(32).also(setting::write).toByteArray())
            }
        }
    }
}
