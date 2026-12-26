package org.yapyap.persistence

import app.cash.sqldelight.Query
import app.cash.sqldelight.driver.jdbc.ConnectionManager
import app.cash.sqldelight.driver.jdbc.JdbcDriver
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.*

/**
 * SQLDelight JDBC driver holding ONE persistent connection for the driver's lifetime.
 *
 * Why: [JdbcSqliteDriver] (used for file DBs) pairs every query outside an explicit
 * transaction with a fresh physical connection open + close. Against SQLCipher each
 * open re-runs the full key derivation (~90ms measured) — so a boot sweep of a few
 * hundred queries burns a minute in KDF alone, and every chat-window load pays
 * ~0.5s for a handful of rows. One connection pays the derivation once per process.
 *
 * This mirrors upstream's own `StaticConnectionManager` (single shared connection,
 * used for memory DBs), extended to file DBs. Soundness rests on the same
 * discipline [org.yapyap.persistence.databaseDispatcher] already documents:
 * every repository funnels through that single thread, schema init runs strictly
 * before any use, and close happens strictly after the last use — so the shared
 * connection is never touched concurrently (and sqlite-jdbc additionally
 * serializes statements on the connection monitor).
 */
internal class SingleConnectionJdbcDriver(
    url: String,
    properties: Properties = Properties(),
) : JdbcDriver(),
    ConnectionManager {
    private val listeners = linkedMapOf<String, MutableSet<Query.Listener>>()
    private val connection: Connection = DriverManager.getConnection(url, properties)

    override var transaction: ConnectionManager.Transaction? = null

    override fun getConnection(): Connection = connection

    override fun closeConnection(connection: Connection) = Unit

    /**
     * A commit that fails (a full disk) is rolled back: upstream leaves the connection inside the transaction, and
     * with one connection every later transaction would then fail until the app restarts.
     */
    override fun Connection.endTransaction() {
        try {
            commit()
        } catch (e: SQLException) {
            leaveTransaction()
            throw e
        }
        autoCommit = true
    }

    private fun Connection.leaveTransaction() {
        // Upstream's own cleanup is skipped by the exception, and the next transaction would count as nested in this one.
        transaction = null
        // SQLite may have rolled back by itself, and then refuses to do it again.
        runCatching { rollback() }
        runCatching { autoCommit = true }
    }

    override fun close() = connection.close()

    override fun addListener(vararg queryKeys: String, listener: Query.Listener) {
        synchronized(listeners) {
            queryKeys.forEach { listeners.getOrPut(it, { linkedSetOf() }).add(listener) }
        }
    }

    override fun removeListener(vararg queryKeys: String, listener: Query.Listener) {
        synchronized(listeners) {
            queryKeys.forEach { listeners[it]?.remove(listener) }
        }
    }

    override fun notifyListeners(vararg queryKeys: String) {
        val listenersToNotify = linkedSetOf<Query.Listener>()
        synchronized(listeners) {
            queryKeys.forEach { listeners[it]?.let(listenersToNotify::addAll) }
        }
        listenersToNotify.forEach(Query.Listener::queryResultsChanged)
    }
}
