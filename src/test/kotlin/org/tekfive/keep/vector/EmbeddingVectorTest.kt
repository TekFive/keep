package org.tekfive.keep.vector

import org.jetbrains.exposed.v1.core.Table
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.UuidDataTable
import org.tekfive.keep.schema.KeepSchema
import org.tekfive.keep.schema.PostgresFreshInstallGenerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EmbeddingVectorTest {
    @Test
    fun `copies input and output arrays and compares components`() {
        val source = floatArrayOf(1f, 2f, 3f)
        val vector = EmbeddingVector(source)
        source[0] = 9f
        val copy = vector.toFloatArray()
        copy[1] = 8f
        val same = EmbeddingVector.of(1f, 2f, 3f)
        assertEquals(same, vector)
        assertEquals(same.hashCode(), vector.hashCode())
        assertNotEquals(EmbeddingVector.of(1f, 2f), vector)
        assertEquals(3, vector.dimensions)
        assertEquals(1f, vector[0])
        assertEquals(2f, vector[1])
        assertEquals(vector, EmbeddingVector.parse(vector.toString()))
    }

    @Test
    fun `rejects empty oversized and nonfinite vectors and mismatched dimensions`() {
        for (values in listOf(floatArrayOf(), FloatArray(16001), floatArrayOf(Float.NaN),
            floatArrayOf(Float.POSITIVE_INFINITY), floatArrayOf(Float.NEGATIVE_INFINITY))) {
            assertFailsWith<IllegalArgumentException> { EmbeddingVector(values) }
        }
        for (size in listOf(0, -1, 16001)) {
            assertFailsWith<IllegalArgumentException> { VectorColumnType(size) }
        }
        val type = VectorColumnType(3)
        val wrong = EmbeddingVector.of(1f, 2f)
        assertFailsWith<IllegalArgumentException> { type.notNullValueToDB(wrong) }
        assertFailsWith<IllegalArgumentException> { type.nonNullValueToString(wrong) }
        assertFailsWith<IllegalArgumentException> { type.valueFromDB("[1,2]") }
        assertFailsWith<IllegalArgumentException> { type.valueFromDB("[1,NaN,3]") }
        assertEquals("?::vector(3)", type.parameterMarker(null))
        assertEquals(EmbeddingVector.of(1f, 2f, 3f), type.valueFromDB("[1, 2, 3]"))
    }

    @Test
    fun `distance validation rejects dimension mismatch and zero cosine query`() {
        val table = object : Table("vectors") {
            val embedding = embeddingVector("embedding", 3)
        }
        assertFailsWith<IllegalArgumentException> { table.embedding.cosineDistance(EmbeddingVector.of(0f, 0f, 0f)) }
        assertFailsWith<IllegalArgumentException> { table.embedding.l2Distance(EmbeddingVector.of(1f, 2f)) }
        table.embedding.l2Distance(EmbeddingVector.of(0f, 0f, 0f))
        table.embedding.negativeInnerProduct(EmbeddingVector.of(0f, 0f, 0f))
    }

    @Test
    fun `HNSW validates options and dimension limit and renders declared metric`() {
        for ((m, ef) in listOf(1 to 64, 101 to 256, 16 to 31, 16 to 1001)) {
            assertFailsWith<IllegalArgumentException> { HnswIndexOptions(m, ef) }
        }
        val table = object : UuidDataTable<VectorRecord>("vectors") {
            val embedding = column(VectorRecord::embedding, dimensions = 3)
            val optional = column(VectorRecord::optional, dimensions = 3)
        }
        assertSame(table.embedding, table.embedding.hnswIndex(VectorMetric.L2,
            HnswIndexOptions(m = 12, efConstruction = 48, concurrently = true), name = "vectors_l2_idx"))
        val schema = object : KeepSchema("app") {
            override val extensions = listOf("vector")
            override val tables = listOf(table)
        }
        val statements = PostgresFreshInstallGenerator.plan(schema).statements
        val index = statements.single { it.startsWith("CREATE INDEX") }
        assertTrue(index.contains("USING \"hnsw\""), index)
        assertTrue(index.contains("\"vector_l2_ops\""), index)
        assertTrue(index.contains("\"ef_construction\" = 48"), index)
        assertTrue(index.contains("\"m\" = 12"), index)
        assertTrue(statements.none { it.contains("CONCURRENTLY") })
        val oversized = object : UuidDataTable<VectorRecord>("oversized") {
            val embedding = column(VectorRecord::embedding, dimensions = 2001)
            val optional = column(VectorRecord::optional, dimensions = 2001)
        }
        assertFailsWith<IllegalArgumentException> { oversized.embedding.hnswIndex() }
    }
}
