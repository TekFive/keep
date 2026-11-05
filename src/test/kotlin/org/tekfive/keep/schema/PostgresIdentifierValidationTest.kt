package org.tekfive.keep.schema

import org.jetbrains.exposed.v1.core.Table
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private const val IDENTIFIER_SCHEMA = "keep_identifier_validation_test"

class PostgresIdentifierValidationTest {
    @Test
    fun `distinct long index names cannot share their first 63 bytes across tables`() {
        val prefix = "i".repeat(63)
        val schema = schema(
            IndexedTable("first_records", "${prefix}_first"),
            IndexedTable("second_records", "${prefix}_second"),
        )

        val failure = assertFailsWith<IllegalArgumentException> { PostgresFreshInstallGenerator.plan(schema) }

        assertContains(failure.message.orEmpty(), "Duplicate index names after PostgreSQL truncation")
    }

    @Test
    fun `index collisions account for incomplete UTF-8 characters at the byte limit`() {
        val prefix = "i".repeat(62)
        val schema = schema(
            IndexedTable("first_records", "${prefix}é_first"),
            IndexedTable("second_records", "${prefix}界_second"),
        )

        val failure = assertFailsWith<IllegalArgumentException> { PostgresFreshInstallGenerator.plan(schema) }

        assertContains(failure.message.orEmpty(), "Duplicate index names after PostgreSQL truncation")
    }

    @Test
    fun `long index name cannot truncate to an existing relation name`() {
        val relationName = "r".repeat(63)
        val schema = schema(
            IndexedTable("records", "${relationName}_idx"),
            object : Table("$IDENTIFIER_SCHEMA.$relationName") {
                val id = integer("id")
            },
        )

        val failure = assertFailsWith<IllegalArgumentException> { PostgresFreshInstallGenerator.plan(schema) }

        assertContains(failure.message.orEmpty(), "Indexes cannot share names with tables, views, or sequences")
    }

    @Test
    fun `long names differing within the retained prefix are accepted`() {
        val prefix = "i".repeat(62)
        val schema = schema(
            IndexedTable("first_records", "${prefix}a_first"),
            IndexedTable("second_records", "${prefix}b_second"),
            IndexedTable("third_records", "short_index"),
        )

        val plan = PostgresFreshInstallGenerator.plan(schema)

        assertEquals(3, plan.statements.count { it.startsWith("CREATE INDEX") })
    }

    @Test
    fun `identifier truncation preserves exact limits and complete multibyte characters`() {
        val ascii = "a".repeat(63)
        assertEquals(ascii, truncatePostgresIdentifier(ascii))
        assertEquals(ascii, truncatePostgresIdentifier(ascii + "suffix"))

        listOf("é", "界", "😀").forEach { character ->
            val bytes = character.toByteArray(Charsets.UTF_8).size
            val exact = "a".repeat(63 - bytes) + character
            assertEquals(exact, truncatePostgresIdentifier(exact))
            assertEquals(exact, truncatePostgresIdentifier(exact + "suffix"))

            val prefix = "a".repeat(64 - bytes)
            assertEquals(prefix, truncatePostgresIdentifier(prefix + character + "suffix"))
        }
    }

    private class IndexedTable(name: String, indexName: String) : Table("$IDENTIFIER_SCHEMA.$name") {
        val value = integer("value").index(indexName)
    }

    private fun schema(vararg declaredTables: Table) = object : KeepSchema(IDENTIFIER_SCHEMA) {
        override val tables = declaredTables.toList()
    }
}
