package org.tekfive.keep.data

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.tekfive.keep.schema.KeepSchema
import org.tekfive.keep.schema.PostgresFreshInstallGenerator
import org.tekfive.keep.schema.PostgresRenderContext
import org.tekfive.keep.schema.PostgresRowTriggerDefinition
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DynamicTargetData : UuidData()
class DynamicSourceData(var targetId: UUID?) : UuidData()

class DynamicForeignKeyTest {
    private fun target(name: String) = object : UuidDataTable<DynamicTargetData>(name) {}
    private fun source(name: String = "references") = object : UuidDataTable<DynamicSourceData>(name) {}
    private fun schema(vararg declared: Table) = object : KeepSchema("app") {
        override val tables = declared.toList()
    }

    @Test
    fun `property helper binds nullable indexed UUID without native foreign key`() {
        val a = target("a")
        val b = target("b")
        val source = source()
        val column = source.dynamicForeignKey(DynamicSourceData::targetId, a, b, onDelete = ReferenceOption.SET_NULL)
        assertEquals(DynamicSourceData::targetId, column.dataProperty)
        assertTrue(column.columnType.nullable)
        assertEquals(listOf(column), source.indices.single().columns)
        assertTrue(source.foreignKeys.isEmpty())
        val triggers = schema(source, a, b).declaredPostgresObjects.filterIsInstance<PostgresRowTriggerDefinition>()
        val deletes = triggers.filter { it.table != source }
        assertEquals(setOf(a, b), deletes.map { it.table }.toSet())
        deletes.forEach {
            assertTrue(it.functionBody(PostgresRenderContext("app")).contains("UPDATE \"app\".\"references\" SET \"target_id\" = NULL"))
        }
    }

    @Test
    fun `supports nullable chaining and resolves defaults after declaration`() {
        val a = target("a")
        for (nullableFirst in listOf(true, false)) {
            val source = source()
            with(source) {
                val column = javaUUID("target_id")
                if (nullableFirst) {
                    val nullable = column.nullable()
                    assertSame(nullable, nullable.dynamicForeignKey(a, onDelete = ReferenceOption.SET_NULL))
                }
                else column.dynamicForeignKey(a, onDelete = ReferenceOption.SET_NULL).nullable()
            }
            PostgresFreshInstallGenerator.plan(schema(source, a))
        }
        val source = source()
        with(source) { dynamicForeignKey("target_id", a, onDelete = ReferenceOption.SET_DEFAULT).default(UUID.randomUUID()) }
        PostgresFreshInstallGenerator.plan(schema(source, a))
    }

    @Test
    fun `rejects invalid declarations and final column definitions`() {
        val a = target("a")
        assertFailsWith<IllegalArgumentException> { source().dynamicForeignKey("target_id") }
        assertFailsWith<IllegalArgumentException> { source().dynamicForeignKey("target_id", a, a) }
        val plain = object : Table("plain") {}
        assertFailsWith<IllegalArgumentException> { plain.javaUUID("target_id").dynamicForeignKey(a) }
        val source = source()
        val column = source.javaUUID("target_id").dynamicForeignKey(a, onDelete = ReferenceOption.SET_NULL)
        assertFailsWith<IllegalArgumentException> { column.dynamicForeignKey(a) }
        assertFailsWith<IllegalArgumentException> { PostgresFreshInstallGenerator.plan(schema(source, a)) }
        assertFailsWith<IllegalArgumentException> { PostgresFreshInstallGenerator.plan(schema(source)) }
        val ordinary = source("ordinary")
        assertFailsWith<IllegalArgumentException> { ordinary.fkey("target_id", a).dynamicForeignKey(a) }
        val foreign = target("other.foreign_target")
        val crossSchema = source("cross_schema")
        crossSchema.dynamicForeignKey("target_id", foreign)
        assertFailsWith<IllegalArgumentException> { schema(crossSchema, foreign).declaredPostgresObjects }
    }

    @Test
    fun `quotes identifiers and generates bounded stable distinct names`() {
        val a = target("target\"name")
        val source = source("source\"name")
        source.javaUUID("target'\"" + "😀".repeat(20)).dynamicForeignKey(a)
        val declarations = schema(source, a).declaredPostgresObjects.filterIsInstance<PostgresRowTriggerDefinition>()
        val triggers = declarations.filter { it.table == a }
        val body = triggers.single().functionBody(PostgresRenderContext("app"))
        assertTrue(body.contains("DELETE FROM \"app\".\"source\"\"name\""), body)
        assertTrue(body.contains("\"target'\"\""), body)
        declarations.forEach {
            assertTrue(it.name.toByteArray().size <= 63)
            assertTrue(it.functionName.toByteArray().size <= 63)
        }
        assertEquals(declarations.map { it.name }, schema(source, a).declaredPostgresObjects.map { it.name })
        assertFalse(triggers.single().name.contains("😀"))
    }
}
