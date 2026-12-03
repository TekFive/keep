package org.tekfive.keep.db

import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tekfive.keep.data.TestDatabase
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DatabaseHandleTest {
    @Test
    fun `two databases isolate cached reads and independent commits`() {
        val primary = TestDatabase.connect()
        val config = TestDatabase.poolConfig()
        val name = "keep_handle_" + UUID.randomUUID().toString().replace("-", "")
        val originalClock = DbConnection.clock
        val admin = DriverManager.getConnection(config.jdbcUrl, config.username, config.password)
        admin.use { connection ->
            connection.createStatement().use { it.execute("CREATE DATABASE $name") }
            try {
                config.jdbcUrl = config.jdbcUrl.substringBeforeLast('/') + "/" + name
                DatabaseHandle.open(config).use { target ->
                    DbConnection.clock = Clock.fixed(Instant.ofEpochMilli(1000), ZoneOffset.UTC)
                    db {
                        assertSame(primary, TransactionManager.current().db)
                        val cache = checkNotNull(TransactionCache.current)
                        cache.put("record", "primary")
                        DbConnection.clock = Clock.fixed(Instant.ofEpochMilli(2000), ZoneOffset.UTC)
                        target.transaction {
                            assertEquals(2000, dbTransactionAt())
                            assertEquals(name, scalar("SELECT current_database()"))
                            assertNull(checkNotNull(TransactionCache.current).get<String>("record"))
                            val auditTx = TransactionManager.current()
                            target.transaction { assertSame(auditTx, TransactionManager.current()) }
                            target.independentTransaction(cache = false) {
                                assertNull(TransactionCache.current)
                                TransactionManager.current().exec("CREATE TABLE committed_marker (id int)")
                            }
                        }
                        assertEquals(1000, dbTransactionAt())
                        assertEquals("primary", cache.get<String>("record"))
                        assertSame(primary, TransactionManager.current().db)
                    }
                    assertFailsWith<IllegalStateException> {
                        target.transaction {
                            TransactionManager.current().exec("INSERT INTO committed_marker VALUES (1)")
                            target.independentTransaction {
                                TransactionManager.current().exec("INSERT INTO committed_marker VALUES (2)")
                            }
                            error("roll back outer insert")
                        }
                    }
                    target.transaction { assertEquals("2", scalar("SELECT id FROM committed_marker")) }
                }
            } finally {
                DbConnection.clock = originalClock
                connection.createStatement().use { it.execute("DROP DATABASE $name") }
                TransactionManager.closeAndUnregister(primary)
            }
        }
    }

    @Test
    fun `pooled connections resolve the requested schema and reject missing schemas`() {
        val setup = TestDatabase.connect()
        val schema = "handle_" + UUID.randomUUID().toString().replace("-", "")
        try {
            transaction(setup) { exec("CREATE SCHEMA $schema") }
            val config = TestDatabase.poolConfig(schema)
            config.maximumPoolSize = 1
            val handle = DatabaseHandle.open(config)
            handle.use {
                assertTrue(it.isReachable())
                it.transaction {
                    assertEquals(schema, scalar("SELECT current_schema()"))
                    TransactionManager.current().exec("SET search_path TO public")
                }
                it.transaction { assertEquals(schema, scalar("SELECT current_schema()")) }
                transaction(setup) { exec("DROP SCHEMA $schema") }
                assertFalse(it.isReachable())
            }
            assertFalse(handle.isReachable())
        } finally {
            transaction(setup) { exec("DROP SCHEMA IF EXISTS $schema") }
            TransactionManager.closeAndUnregister(setup)
        }
    }

    private fun scalar(sql: String): String {
        return checkNotNull(TransactionManager.current().exec(sql) { rows ->
            check(rows.next())
            rows.getString(1)
        })
    }
}
