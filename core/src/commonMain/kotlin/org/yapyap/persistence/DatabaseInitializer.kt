package org.yapyap.persistence

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent

internal class DatabaseInitializer(
    private val schema: SqlSchema<QueryResult.Value<Unit>>,
) {
    /**
     * Creates the schema in a new store; true when it did (the store was new).
     *
     * The schema has no migrations yet: a store written by any other schema version is
     * refused, and the app's data has to be cleared before it starts again.
     */
    fun initialize(driver: SqlDriver): Boolean {
        setForeignKeys(driver, enabled = true)

        val currentVersion = readUserVersion(driver)
        val targetVersion = schema.version

        if (currentVersion == 0L) {
            schema.create(driver)
            setUserVersion(driver, targetVersion)
            AppLog.info(
                component = LogComponent.DATABASE,
                event = LogEvent.DATABASE_INITIALIZED,
                message = "Database schema created",
                fields = mapOf("version" to targetVersion),
            )
            return true
        }
        check(currentVersion == targetVersion) {
            "The database was written by schema version $currentVersion, this build uses " +
                "$targetVersion and has no migration between them: clear the app's data"
        }
        AppLog.debug(
            component = LogComponent.DATABASE,
            event = LogEvent.DATABASE_INITIALIZED,
            message = "Database schema already up to date",
            fields = mapOf("version" to currentVersion),
        )
        return false
    }

    private fun readUserVersion(driver: SqlDriver): Long {
        return driver.executeQuery(
            identifier = null,
            sql = "PRAGMA user_version",
            mapper = { cursor ->
                if (!cursor.next().value) {
                    QueryResult.Value(0L)
                } else {
                    QueryResult.Value(cursor.getLong(0) ?: 0L)
                }
            },
            parameters = 0,
            binders = null,
        ).value
    }

    private fun setForeignKeys(driver: SqlDriver, enabled: Boolean) {
        driver.execute(
            identifier = null,
            sql = "PRAGMA foreign_keys = ${if (enabled) "ON" else "OFF"}",
            parameters = 0,
            binders = null,
        )
    }

    private fun setUserVersion(driver: SqlDriver, version: Long) {
        driver.execute(
            identifier = null,
            sql = "PRAGMA user_version = $version",
            parameters = 0,
            binders = null,
        )
    }
}
