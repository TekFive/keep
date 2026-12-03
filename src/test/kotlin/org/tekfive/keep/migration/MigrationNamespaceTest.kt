package org.tekfive.keep.migration

import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tekfive.keep.data.TestDatabase
import org.tekfive.keep.db.DatabaseHandle
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MigrationNamespaceTest {
    private fun migration(name: String, migrationBody: (JdbcTransaction) -> Unit): Migration {
        return object : Migration {
            override val version = 1L
            override val name = name
            override fun apply(tx: JdbcTransaction) {
                migrationBody(tx)
            }
        }
    }

    @Test
    fun `two modules share a schema while preserving each version history and the caller's transaction`() {
        val admin = TestDatabase.connect()
        val schema = "keep_mr_" + UUID.randomUUID().toString().replace("-", "")
        transaction(admin) { exec("CREATE SCHEMA $schema") }
        try {
            DatabaseHandle.open(TestDatabase.poolConfig(schema)).use { handle ->
                handle.transaction {
                    SchemaUtils.create(MigrationHistoryTable)
                    MigrationHistoryTable.insert {
                        it[version] = 1L
                        it[name] = "legacy version"
                        it[appliedAt] = 0L
                        it[appliedBy] = "legacy"
                    }
                }
                val first = migration("first") { it.exec("CREATE TABLE first_module (id integer)") }
                val second = migration("second") { it.exec("CREATE TABLE second_module (id integer)") }
                val previouslyApplied = migration("legacy") { error("The existing history should skip V1.") }
                handle.transaction {
                    val tx = TransactionManager.current()
                    tx.exec("CREATE TABLE pending_work (id integer)")
                    MigrationRunner.run(handle, listOf(previouslyApplied))
                    MigrationRunner.run(handle, listOf(first), namespace = "first")
                    MigrationRunner.run(handle, listOf(second), namespace = "second")
                    tx.rollback()
                }
                MigrationRunner.run(handle, listOf(first), namespace = "first")
                MigrationRunner.run(handle, listOf(second), namespace = "second")

                handle.transaction {
                    val firstHistory = MigrationHistoryTable.forNamespace("first")
                    val secondHistory = MigrationHistoryTable.forNamespace("second")
                    assertEquals("first", firstHistory.selectAll().single()[firstHistory.name])
                    assertEquals("second", secondHistory.selectAll().single()[secondHistory.name])
                    assertEquals("legacy version", MigrationHistoryTable.selectAll().single()[MigrationHistoryTable.name])
                    val tx = TransactionManager.current()
                    val tables = tx.exec(
                        "SELECT table_name FROM information_schema.tables WHERE table_schema = '$schema'",
                    ) { result ->
                        buildSet {
                            while (result.next()) {
                                add(result.getString(1))
                            }
                        }
                    }
                    assertEquals(
                        setOf("first_module", "second_module", firstHistory.tableName,
                            secondHistory.tableName, MigrationHistoryTable.tableName),
                        tables,
                    )
                }
            }
        } finally {
            transaction(admin) { exec("DROP SCHEMA $schema CASCADE") }
        }
    }

    @Test
    fun `legacy migration uses its caller's session and commits the applied version`() {
        val admin = TestDatabase.connect()
        val schema = "keep_mr_" + UUID.randomUUID().toString().replace("-", "")
        transaction(admin) { exec("CREATE SCHEMA $schema") }
        try {
            transaction(admin) {
                exec("SET search_path TO $schema")
                MigrationRunner.run(listOf(migration("legacy") { it.exec("CREATE TABLE legacy_record (id integer)") }))
                rollback()
            }
            transaction(admin) {
                val name = exec("SELECT name FROM $schema.keep_schema_migrations WHERE version = 1") { result ->
                    check(result.next())
                    result.getString(1)
                }
                assertEquals("legacy", name)
                val count = exec("SELECT count(*) FROM $schema.legacy_record") { result ->
                    check(result.next())
                    result.getLong(1)
                }
                assertEquals(0L, count)
            }
        } finally {
            transaction(admin) { exec("DROP SCHEMA $schema CASCADE") }
        }
    }

    @Test
    fun `namespace names are unambiguous within PostgreSQL identifier limits`() {
        for (invalid in listOf("", "MixedCase", "another.schema", "a".repeat(63), "1bad")) {
            assertFailsWith<IllegalArgumentException> { MigrationHistoryTable.forNamespace(invalid) }
        }
    }
}
