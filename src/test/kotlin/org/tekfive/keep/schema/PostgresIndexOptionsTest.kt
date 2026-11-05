package org.tekfive.keep.schema

import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.tekfive.keep.migration.dynamic.SqlExpression
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PostgresIndexOptionsTest {
    private val items = object : Table("items") {
        val embedding = text("embedding")
    }

    @Test
    fun `operator classes render outside expressions and storage options precede predicates`() {
        val definition = items.postgresObjects {
            index("items_vector_idx", listOf(items.embedding.indexKey(operatorClass = "vector_cosine_ops")),
                method = "hnsw", storageParameters = mapOf("m" to 16, "ef_construction" to 80),
                predicate = SqlExpression("embedding IS NOT NULL"), concurrently = true)
        }.single() as PostgresIndexDefinition
        val sql = definition.createStatements(PostgresRenderContext("app")).single()
        assertTrue(sql.contains("USING \"hnsw\" (\"embedding\" \"vector_cosine_ops\")"), sql)
        assertTrue(sql.contains("WITH (\"ef_construction\" = 80, \"m\" = 16) WHERE embedding IS NOT NULL"), sql)
        assertTrue(definition.concurrently)
        assertFalse(sql.contains("CONCURRENTLY"), "Fresh installation remains transactional")

        val expression = items.postgresObjects {
            index("items_expression_idx", listOf(PostgresIndexKey.ExpressionKey(
                SqlExpression("embedding::vector(3)"), SortOrder.ASC, "vector_l2_ops")), method = "hnsw")
        }.single().createStatements(PostgresRenderContext("app")).single()
        assertTrue(expression.contains("((embedding::vector(3)) \"vector_l2_ops\" ASC)"), expression)
    }

    @Test
    fun `rejects invalid operator classes and integer storage options`() {
        for (name in listOf("", " ", "public.vector_l2_ops", "x".repeat(64), "bad\u0000name")) {
            assertFailsWith<IllegalArgumentException> { items.embedding.indexKey(operatorClass = name) }
        }
        for (options in listOf(mapOf("m" to 0), mapOf("m" to -1), mapOf("bad key" to 1), mapOf("M" to 1))) {
            assertFailsWith<IllegalArgumentException> {
                items.postgresObjects { index("invalid_idx", items.embedding, storageParameters = options) }
            }
        }
        val options = mutableMapOf("fillfactor" to 70)
        val definition = items.postgresObjects {
            index("items_idx", items.embedding, storageParameters = options)
        }.single() as PostgresIndexDefinition
        options["fillfactor"] = 20
        assertEquals(mapOf("fillfactor" to 70), definition.storageParameters)
    }
}
