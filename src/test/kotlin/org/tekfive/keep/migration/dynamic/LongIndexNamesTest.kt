package org.tekfive.keep.migration.dynamic

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tekfive.keep.data.TestDatabase
import org.tekfive.keep.data.indexWithStandardName
import org.tekfive.keep.schema.KeepSchema
import org.tekfive.keep.schema.PostgresFreshInstallGenerator
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val LONG_INDEX_SCHEMA = "keep_long_index_names_test"
private const val LONG_TABLE = "opportunity_document_version_relationship_associations"
private const val LONG_COLUMN = "parent_record_id"

class LongIndexNamesTest {
    private lateinit var database: Database
    private val parents = object : Table("$LONG_INDEX_SCHEMA.parents") {
        val id = integer("id")
        override val primaryKey = PrimaryKey(id)
    }

    private inner class ChildTable(name: String, columnName: String, withIndex: Boolean = true) :
        Table("$LONG_INDEX_SCHEMA.$name") {
        val parentId = integer(columnName).references(parents.id, fkName = "child_parent_fk")

        init {
            if (withIndex) parentId.indexWithStandardName()
        }
    }

    @BeforeTest
    fun setup() {
        database = TestDatabase.connect()
        transaction(database) { exec("DROP SCHEMA IF EXISTS $LONG_INDEX_SCHEMA CASCADE") }
    }

    @AfterTest
    fun cleanup() {
        transaction(database) { exec("DROP SCHEMA IF EXISTS $LONG_INDEX_SCHEMA CASCADE") }
    }

    @Test
    fun `fresh foreign key index with a truncated name survives planning and execution`() {
        val child = ChildTable(LONG_TABLE, LONG_COLUMN)
        val schema = schema(child)
        install(schema)
        val before = indexes(LONG_TABLE)
        assertEquals(setOf("${LONG_TABLE}_${LONG_COLUMN}_ix".take(63)), before.keys)

        listOf(true, false).forEach { nonDestructive ->
            val plan = PostgresMigrationGenerator.plan(database, schema, nonDestructive)
            assertEquals(emptyList(), plan.sqlStatements)
            assertTrue(plan.suppressedStatements.isEmpty())
            plan.execute(database)
            assertEquals(before, indexes(LONG_TABLE), "Index identity must survive migration execution")
            assertTrue(PostgresMigrationGenerator.plan(database, schema, nonDestructive).isEmpty)
        }
    }

    @Test
    fun `index names truncate at a complete UTF-8 character before the byte limit`() {
        val tableName = "unicode_" + "x".repeat(53)
        val child = ChildTable(tableName, "éé")
        val schema = schema(child)
        install(schema)
        val before = indexes(tableName)
        // The underscore ends at byte 62; the following two-byte character cannot fit.
        assertEquals(setOf("${tableName}_"), before.keys)
        assertEquals(62, before.keys.single().toByteArray(Charsets.UTF_8).size)

        listOf(true, false).forEach { nonDestructive ->
            val plan = PostgresMigrationGenerator.plan(database, schema, nonDestructive)
            assertEquals(emptyList(), plan.sqlStatements)
            assertTrue(plan.suppressedStatements.isEmpty())
            plan.execute(database)
            assertEquals(before, indexes(tableName))
            assertTrue(PostgresMigrationGenerator.plan(database, schema, nonDestructive).isEmpty)
        }
    }

    @Test
    fun `removing a long index declaration still drops its truncated database index`() {
        install(schema(ChildTable(LONG_TABLE, LONG_COLUMN)))
        val name = indexes(LONG_TABLE).keys.single()
        val withoutIndex = schema(ChildTable(LONG_TABLE, LONG_COLUMN, withIndex = false))

        val plan = PostgresMigrationGenerator.plan(database, withoutIndex, nonDestructive = false)
        assertEquals(name, assertIs<DropIndex>(plan.statements.single()).name.name)
        plan.execute(database)

        assertTrue(indexes(LONG_TABLE).isEmpty())
        assertTrue(PostgresMigrationGenerator.plan(database, withoutIndex, false).isEmpty)
    }

    @Test
    fun `missing long foreign key index is recreated and then recognized`() {
        assertMissingIndexRestored(LONG_TABLE, LONG_COLUMN)
    }

    @Test
    fun `missing long Unicode index is recreated and then recognized`() {
        assertMissingIndexRestored("unicode_" + "x".repeat(53), "éé")
    }

    private fun assertMissingIndexRestored(tableName: String, columnName: String) {
        val schema = schema(ChildTable(tableName, columnName))
        install(schema)
        val name = indexes(tableName).keys.single()
        transaction(database) { exec("DROP INDEX \"$LONG_INDEX_SCHEMA\".\"$name\"") }

        val plan = PostgresMigrationGenerator.plan(database, schema, nonDestructive = true)
        assertEquals(name, assertIs<CreateIndex>(plan.statements.single()).definition.name.name)
        plan.execute(database)

        assertEquals(setOf(name), indexes(tableName).keys)
        assertTrue(PostgresMigrationGenerator.plan(database, schema, true).isEmpty)
    }

    private fun schema(child: Table) = object : KeepSchema(LONG_INDEX_SCHEMA) {
        override val tables = listOf(parents, child)
    }

    private fun install(schema: KeepSchema) {
        transaction(database) {
            PostgresFreshInstallGenerator.plan(schema).statements.forEach { exec(it) }
        }
    }

    private fun indexes(tableName: String): Map<String, Long> = transaction(database) {
        exec(
            """
            SELECT index_relation.relname, index_relation.oid::bigint
            FROM pg_index index_info
            JOIN pg_class index_relation ON index_relation.oid = index_info.indexrelid
            WHERE index_info.indrelid = '$LONG_INDEX_SCHEMA.$tableName'::regclass
            """.trimIndent(),
        ) { result ->
            buildMap {
                while (result.next()) put(result.getString(1), result.getLong(2))
            }
        }!!
    }
}
