package org.tekfive.keep.db

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.inTopLevelTransaction
import java.io.Closeable

/** Owns a PostgreSQL pool. Supply the desired PostgreSQL schema through [HikariConfig.setSchema]. */
class DatabaseHandle private constructor(
    private val pool: HikariDataSource,
    val database: Database,
) : Closeable {
    /** Joins the current transaction on this handle. A different target always uses its own transaction. */
    fun <T> transaction(cache: Boolean = DbConnection.defaultCacheEnabled(), block: () -> T): T {
        check(!pool.isClosed) { "Database handle is closed." }
        if (TransactionManager.currentOrNull()?.db === database) {
            return DbConnection.inScope(cache, block)
        }
        return independentTransaction(cache, block)
    }

    /** Opens a separate transaction even when the caller already has a transaction on this handle. */
    fun <T> independentTransaction(cache: Boolean = DbConnection.defaultCacheEnabled(), block: () -> T): T {
        check(!pool.isClosed) { "Database handle is closed." }
        return inTopLevelTransaction(database) { DbConnection.inScope(cache, block) }
    }

    fun isReachable(validationTimeoutSeconds: Int = 5): Boolean {
        return runCatching {
            independentTransaction(cache = false) { dbConnection().isValid(validationTimeoutSeconds) }
        }.getOrDefault(false)
    }

    override fun close() {
        synchronized(TransactionManager) {
            if (pool.isClosed) {
                return
            }
            TransactionManager.closeAndUnregister(database)
            pool.close()
            openHandles--
            restoreImplicitDefault()
        }
    }

    companion object {
        private var pinnedDefault: Database? = null
        private var openHandles = 0

        internal fun onApplicationStartup(database: Database) {
            synchronized(TransactionManager) {
                if (pinnedDefault != null && TransactionManager.defaultDatabase === pinnedDefault) {
                    pinnedDefault = database
                    TransactionManager.defaultDatabase = database
                }
            }
        }

        private fun restoreImplicitDefault() {
            if (openHandles == 0) {
                if (TransactionManager.defaultDatabase === pinnedDefault) {
                    TransactionManager.defaultDatabase = null
                }
                pinnedDefault = null
            }
        }

        /** A configured schema must exist and be accessible to the connecting role. */
        fun open(config: HikariConfig): DatabaseHandle {
            val pool = HikariDataSource(config)
            try {
                synchronized(TransactionManager) {
                    // Exposed otherwise uses its most recently registered database as the implicit target.
                    if (TransactionManager.defaultDatabase == null) {
                        pinnedDefault = TransactionManager.primaryDatabase
                        TransactionManager.defaultDatabase = pinnedDefault
                    }
                    Database.registerDialectMetadata(PostgreSQLDialect.dialectName) { PostgresMetadata() }
                    val database = Database.connect({
                        val connection = pool.connection
                        try {
                            val schema = pool.schema
                            if (schema != null && connection.schema != schema) {
                                connection.schema = schema
                                check(connection.schema == schema) {
                                    "The database connection did not select the configured schema."
                                }
                            }
                            CommitGuardConnection.wrap(connection)
                        } catch (failure: Throwable) {
                            connection.close()
                            throw failure
                        }
                    }, DatabaseConfig {
                        explicitDialect = PostgreSQLDialect()
                        defaultMaxAttempts = 1
                        useNestedTransactions = true
                    })
                    openHandles++
                    return DatabaseHandle(pool, database)
                }
            } catch (failure: Throwable) {
                synchronized(TransactionManager) { restoreImplicitDefault() }
                pool.close()
                throw failure
            }
        }
    }
}
