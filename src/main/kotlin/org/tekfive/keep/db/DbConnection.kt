package org.tekfive.keep.db

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.inTopLevelTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tekfive.ack.Ack
import java.io.Closeable
import java.sql.Connection
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant

private const val VALIDATION_TIMEOUT_SECONDS = 5

fun dbTransactionAt(): Long = DbConnection.transactionAt

/**
 * Returns PostgreSQL's start timestamp for the current transaction, or [Instant.now] outside one.
 * Works with both KEEP [db] and Exposed JDBC transactions.
 * Reads the database timestamp on each call so a manual commit or rollback starts a fresh value.
 */
fun dbTransactionInstant(): Instant {
    val transaction = TransactionManager.currentOrNull() ?: return Instant.now()
    return checkNotNull(transaction.exec("SELECT transaction_timestamp()") { result ->
        check(result.next()) { "PostgreSQL did not return the transaction timestamp" }
        result.getTimestamp(1).toInstant()
    }) { "PostgreSQL did not return the transaction timestamp" }
}


fun dbConnection(): Connection {
    val connection = TransactionManager.current().connection.connection as Connection?
        ?: throw IllegalStateException("Current thread not running in database transactional context.")
    return CommitGuardConnection.wrap(connection)
}

/**
 * Prevents commits on the current transaction/connection until [block] returns or throws.
 * Requires an active transaction. Nested scopes are supported; rollback remains allowed.
 * Commit attempts throw [IllegalStateException], including [dbCommitQuietly].
 * The enclosing transaction can commit normally after the scope ends.
 *
 * Guards KEEP/Exposed transaction commits and JDBC commit/auto-commit changes through
 * [dbConnection] or connections opened by [DbConnection]. Raw transaction-control SQL and
 * direct driver connections bypass this guard; do not use them inside the scope.
 */
fun <T> noDbCommit(block: () -> T): T {
    val transaction = checkNotNull(TransactionManager.currentOrNull()) {
        "noDbCommit requires an active database transaction."
    }
    val connection = dbConnection()
    val interceptor = object : StatementInterceptor {
        override fun beforeCommit(transaction: Transaction) {
            CommitGuardConnection.checkCommitAllowed(connection)
        }
    }
    // A savepoint transaction shares its parent's connection. Guard retained references to
    // those outer transactions too, without affecting transactions on another connection.
    val transactions = generateSequence(transaction) { it.outerTransaction }
        .filter { CommitGuardConnection.sameConnection(connection, it.connection.connection as Connection) }
        .toList()
    CommitGuardConnection.enter(connection)
    try {
        transactions.forEach { it.registerInterceptor(interceptor) }
        return block()
    } finally {
        transactions.forEach { it.unregisterInterceptor(interceptor) }
        CommitGuardConnection.leave(connection)
    }
}

fun dbCommitQuietly() {
    try {
        dbCommit()
    } catch (e: DbCommitNotAllowedException) {
        throw e
    } catch (e: Exception) {}
}

fun dbCommit(): Boolean {
    val transaction = TransactionManager.currentOrNull() ?: return false
    CommitGuardConnection.checkCommitAllowed(transaction.connection.connection as Connection)
    transaction.commit()
    return true
}

fun rollback(): Boolean {
    return TransactionManager.currentOrNull()?.rollback() != null
}

fun inDbTransaction(): Boolean = TransactionManager.currentOrNull() != null

fun <T> db(cache: Boolean = DbConnection.defaultCacheEnabled(), nestTransactions: Boolean = false, block: () -> T): T {
    val current = TransactionManager.currentOrNull()
    if (current != null && !nestTransactions) {
        return DbConnection.inScope(cache, block)
    }
    val parentCache = TransactionCache.current
    try {
        return transaction(current?.db) { DbConnection.inScope(cache, block) }
    } finally {
        if (current != null) {
            // A savepoint can update rows already cached by the enclosing transaction.
            parentCache?.store?.clear()
        }
    }
}

object DbConnection {
    var clock: Clock = Clock.systemUTC()

    private class Start(val transaction: Transaction, val millis: Long)
    private val start = ThreadLocal<Start>()

    val transactionAt: Long
        get() {
            val value = start.get()
            if (value != null && value.transaction === TransactionManager.currentOrNull()) {
                return value.millis
            }
            return clock.millis()
        }

    internal fun <T> inScope(cache: Boolean, block: () -> T): T {
        val current = TransactionManager.current()
        val previous = start.get()
        if (previous?.transaction === current) {
            return if (cache) TransactionCache(block) else block()
        }
        start.set(Start(current, clock.millis()))
        try {
            return if (cache) TransactionCache(block) else block()
        } finally {
            if (previous == null) {
                start.remove()
            } else {
                start.set(previous)
            }
        }
    }

    val jdbcDriver = Ack.string("JDBC_DRIVER", "org.postgresql.Driver", description = "JDBC driver class name.")

    val jdbcUrl = Ack.string("JDBC_URL", description = "JDBC connection URL for the application database.")

    val jdbcUser = Ack.string("JDBC_USER", "", description = "Database user name.")

    val jdbcPassword = Ack.secret("JDBC_PASSWORD", "", description = "Database password.")

    val useConnectionPool = Ack.boolean("POOL_JDBC_CONNECTIONS", false, description = "Whether to use a HikariCP connection pool.")

    val maximumPoolSize = Ack.int("JDBC_CONNECTION_MAX", 25, description = "Maximum size of the JDBC connection pool.")

    val minimumIdle = Ack.int("JDBC_CONNECTION_MIN_IDLE", maximumPoolSize, description = "Minimum number of idle connections in the pool.")

    val maxLifetimeSeconds = Ack.int("JDBC_CONNECTION_MAX_LIFETIME_SECONDS", 1800, description = "Maximum lifetime in seconds of a pooled connection.")

    val idleTimeoutSeconds = Ack.int("JDBC_CONNECTION_IDLE_TIMEOUT_SECONDS", 600, description = "Idle timeout in seconds before a pooled connection is retired.")

    val connectionTimeoutSeconds = Ack.int("JDBC_CONNECTION_TIMEOUT_SECONDS", 30, description = "Seconds to wait for a connection from the pool before failing.")

    // Logs a stack trace if a connection is held too long. This is your "smoke detector" for unclosed transactions.
    val leakDetectionThresholdSeconds = Ack.int("JDBC_CONNECTION_LEAK_DETECTION_THRESHOLD_SECONDS", 30, description = "Seconds a connection may be held before a leak is logged.")
    
    
    val defaultCacheEnabled = Ack.boolean("JDBC_DEFAULT_CACHE_ENABLED", true, description = "Whether the default per-transaction query cache is enabled.")
    

    private var closeableDataSource: Closeable? = null

    private var connectionProvider: ConnectionProvider? = null
    private var database: Database? = null

    val isStarted: Boolean get() = connectionProvider != null

    fun isReachable(validationTimeoutSeconds: Int = VALIDATION_TIMEOUT_SECONDS): Boolean =
        runCatching {
            val target = database
            if (target == null) {
                db(cache = false) { dbConnection().isValid(validationTimeoutSeconds) }
            } else {
                inTopLevelTransaction(target) {
                    dbConnection().isValid(validationTimeoutSeconds)
                }
            }
        }.getOrDefault(false)

    fun startup() {
        check(connectionProvider == null) { "DB is already started."}
        jdbcUrl.checkDefined()
        Class.forName(jdbcDriver())

        val connectionProvider: ConnectionProvider = if (useConnectionPool()) {
            val config = HikariConfig().apply {
                jdbcUrl = jdbcUrl()
                username = jdbcUser()
                password = jdbcPassword()
                driverClassName = jdbcDriver()

                maximumPoolSize = maximumPoolSize()
                minimumIdle = minimumIdle()

                connectionTimeout = connectionTimeoutSeconds() * 1000L
                maxLifetime = maxLifetimeSeconds() * 1000L
                idleTimeout = idleTimeoutSeconds() * 1000L

                leakDetectionThreshold = leakDetectionThresholdSeconds() * 1000L
            }

            val dataSource = HikariDataSource(config).also { closeableDataSource = it }
            object : ConnectionProvider {
                override fun getConnection(): Connection {
                    return dataSource.connection
                }
            }

        } else {
            object : ConnectionProvider {
                override fun getConnection(): Connection {
                    return DriverManager.getConnection(jdbcUrl(), jdbcUser(), jdbcPassword())
                }
            }
        }

        Database.registerDialectMetadata(PostgreSQLDialect.dialectName) { PostgresMetadata() }
        val applicationDatabase = Database.connect({ CommitGuardConnection.wrap(connectionProvider.getConnection()) }, DatabaseConfig {
            explicitDialect = PostgreSQLDialect()
            defaultMaxAttempts = 1
            useNestedTransactions = true
        })
        database = applicationDatabase
        this.connectionProvider = connectionProvider
        DatabaseHandle.onApplicationStartup(applicationDatabase)
    }

    fun createConnection(): Connection {
        val connection = connectionProvider?.getConnection()
            ?: throw IllegalStateException("DB has not been started.")
        return CommitGuardConnection.wrap(connection)
    }

    fun shutdown() {
        database?.let { TransactionManager.closeAndUnregister(it) }
        database = null
        closeableDataSource?.close()
        closeableDataSource = null
        connectionProvider = null
    }
}

private fun interface ConnectionProvider {
    fun getConnection(): Connection
}
