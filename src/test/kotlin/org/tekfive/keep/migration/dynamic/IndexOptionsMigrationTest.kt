package org.tekfive.keep.migration.dynamic

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tekfive.keep.data.TestDatabase
import org.tekfive.keep.schema.KeepSchema
import org.tekfive.keep.schema.PostgresFreshInstallGenerator
import org.tekfive.keep.schema.indexKey
import org.tekfive.keep.schema.postgresObjects
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val INDEX_OPTIONS_SCHEMA = "keep_index_options"

private class IndexOptionsSchema(fillfactor: Int?, operatorClass: String? = "text_pattern_ops", concurrent: Boolean = false) :
    KeepSchema(INDEX_OPTIONS_SCHEMA) {
    private val items = object : Table("$INDEX_OPTIONS_SCHEMA.items") {
        val id = integer("id")
        val label = text("label")
        override val primaryKey = PrimaryKey(id)
    }
    override val tables = listOf(items)
    override val postgresObjects = items.postgresObjects {
        index("items_label_idx", listOf(items.label.indexKey(operatorClass = operatorClass)),
            storageParameters = fillfactor?.let { mapOf("fillfactor" to it) }.orEmpty(), concurrently = concurrent)
    }
}

class IndexOptionsMigrationTest {
    private lateinit var database: Database

    @BeforeTest fun setup() { database = TestDatabase.connect() }
    @AfterTest fun cleanup() { transaction(database) { exec("DROP SCHEMA IF EXISTS $INDEX_OPTIONS_SCHEMA CASCADE") } }

    @Test
    fun `changes index storage parameters and operator classes then converges`() {
        val initial = IndexOptionsSchema(70)
        transaction(database) { PostgresFreshInstallGenerator.plan(initial).statements.forEach { exec(it) } }
        assertTrue(PostgresMigrationGenerator.plan(database, initial, true).isEmpty)

        val changed = IndexOptionsSchema(80, operatorClass = "text_ops")
        val plan = PostgresMigrationGenerator.plan(database, changed, true)
        assertEquals(1, plan.statements.filterIsInstance<DropIndex>().size)
        assertEquals(mapOf("fillfactor" to 80), plan.statements.filterIsInstance<CreateIndex>().single().definition.storageParameters)
        plan.execute(database)
        val converged = PostgresMigrationGenerator.plan(database, changed, true)
        assertTrue(converged.isEmpty, converged.sqlStatements.joinToString("\n"))

        val defaults = IndexOptionsSchema(null, operatorClass = "text_ops")
        PostgresMigrationGenerator.plan(database, defaults, true).execute(database)
        assertTrue(PostgresMigrationGenerator.plan(database, defaults, true).isEmpty)
    }

    @Test
    fun `concurrent migration replacement uses autocommit while fresh install is transactional`() {
        val initial = IndexOptionsSchema(70, concurrent = true)
        val install = PostgresFreshInstallGenerator.plan(initial)
        assertFalse(install.statements.any { it.contains("CONCURRENTLY") })
        transaction(database) { install.statements.forEach { exec(it) } }
        val desired = IndexOptionsSchema(90, concurrent = true)
        val plan = PostgresMigrationGenerator.plan(database, desired, true)
        assertTrue(plan.statements.filterIsInstance<DropIndex>().single().concurrently)
        assertTrue(plan.statements.filterIsInstance<CreateIndex>().single().concurrently)
        assertTrue(plan.statements.all { it.transactionRequirement == TransactionRequirement.AUTOCOMMIT })
        plan.executeAutocommit(database)
        assertTrue(PostgresMigrationGenerator.plan(database, desired, true).isEmpty)
    }
}
