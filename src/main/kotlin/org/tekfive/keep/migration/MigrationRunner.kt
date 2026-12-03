package org.tekfive.keep.migration

import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.slf4j.LoggerFactory
import org.tekfive.keep.db.DatabaseHandle
import org.tekfive.keep.db.db
import org.tekfive.keep.db.dbCommit
import java.net.InetAddress

/**
 * Applies database migrations supplied as an ordered list. Safe to call
 * concurrently from multiple JVM instances connected to the same database:
 * a PostgreSQL session-level advisory lock serializes peers for each migration.
 * Re-reading history inside the lock (after acquiring it) makes the
 * "did a peer already apply this?" check race-free.
 *
 * Session-level locks (not transaction-scoped) are used because DDL statements
 * executed inside [Migration.apply] — e.g. via [SchemaUtils.create] — may commit
 * the current transaction, which would release a transaction-scoped lock early.
 * Session-level locks survive individual transaction commits and are released
 * explicitly after the history row is committed.
 *
 * Fresh database: the runner first ensures [MigrationHistoryTable] exists,
 * then walks the supplied list in ascending [Migration.version] order,
 * applying every entry whose version is not yet in history.
 *
 * Existing database: the same code path runs — already-applied versions
 * are simply filtered out.
 */
object MigrationRunner {

    /**
     * Fixed key for postgres advisory locks. Any positive 64-bit constant
     * unique to this codebase works; the value itself has no meaning beyond
     * "the migration lock".
     */
    private const val ADVISORY_LOCK_KEY: Long = 4_705_485_869_215_232_402L

    private val log = LoggerFactory.getLogger(MigrationRunner::class.java)

    /** Uses the current transaction when present. Applying a migration commits that transaction. */
    fun run(migrations: List<Migration>) {
        runMigrations(migrations, MigrationHistoryTable) { work -> db(block = work) }
    }

    /** Runs migrations on independent connections to [handle], even when the caller has an open transaction. */
    fun run(handle: DatabaseHandle, migrations: List<Migration>, namespace: String? = null) {
        val history = if (namespace == null) MigrationHistoryTable else MigrationHistoryTable.forNamespace(namespace)
        runMigrations(migrations, history) { work ->
            handle.independentTransaction(cache = false, block = work)
        }
    }

    private fun runMigrations(
        migrations: List<Migration>,
        history: MigrationHistory,
        transaction: (() -> Unit) -> Unit,
    ) {
        validate(migrations)
        transaction {
            // The catalog change becomes visible when this transaction commits, including on an ambient connection.
            TransactionManager.current().exec("SELECT pg_advisory_xact_lock($ADVISORY_LOCK_KEY)")
            SchemaUtils.create(history)
        }
        for (migration in migrations.sortedBy { it.version }) {
            transaction { withMigrationLock { tx -> applyIfPending(tx, history, migration) } }
        }
    }

    private fun applyIfPending(tx: JdbcTransaction, history: MigrationHistory, migration: Migration) {
        if (history.selectAll().where { history.version eq migration.version }.any()) {
            log.debug("Migration V{}: {} already applied; skipping", migration.version, migration.name)
            return
        }

        log.info("Applying migration V{}: {}", migration.version, migration.name)
        migration.apply(tx)
        history.insert {
            it[version] = migration.version
            it[name] = migration.name
            it[appliedAt] = System.currentTimeMillis()
            it[appliedBy] = appliedByIdentifier()
        }
        // Waiting peers must see the completed migration before the session-level lock is released.
        dbCommit()
    }

    private fun withMigrationLock(block: (JdbcTransaction) -> Unit) {
        val tx = TransactionManager.current()
        tx.exec("SELECT pg_advisory_lock($ADVISORY_LOCK_KEY)")
        try {
            block(tx)
        } catch (failure: Throwable) {
            rollbackBeforeUnlock(tx, failure)
            throw failure
        } finally {
            releaseLock(tx)
        }
    }

    private fun rollbackBeforeUnlock(tx: JdbcTransaction, cause: Throwable) {
        try {
            tx.rollback()
        } catch (e: Exception) {
            cause.addSuppressed(e)
            log.warn("Failed to roll back migration transaction before releasing advisory lock", e)
        }
    }

    /**
     * Best-effort lock release. Runs in a finally block so it executes even
     * when the surrounding transaction is rolling back. Postgres advisory
     * unlock operates on the connection session, not the transaction, so it
     * succeeds regardless of transaction state. Failure here is logged but
     * not rethrown — we already have a primary exception to propagate.
     */
    private fun releaseLock(tx: JdbcTransaction) {
        try {
            tx.exec("SELECT pg_advisory_unlock($ADVISORY_LOCK_KEY)")
        } catch (e: Exception) {
            log.warn("Failed to release migration advisory lock; connection may be poisoned", e)
        }
    }

    private fun validate(migrations: List<Migration>) {
        if (migrations.isEmpty()) {
            throw MigrationConfigurationException("No migrations supplied to MigrationRunner.run")
        }
        val duplicates = migrations.groupingBy { it.version }.eachCount().filterValues { it > 1 }.keys
        if (duplicates.isNotEmpty()) {
            throw MigrationConfigurationException("Duplicate migration versions: $duplicates")
        }
        migrations.firstOrNull { it.version <= 0 }?.let {
            throw MigrationConfigurationException(
                "Migration version must be > 0; got ${it.version} for ${it.name}"
            )
        }
    }

    private fun appliedByIdentifier(): String =
        runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("unknown")
}
