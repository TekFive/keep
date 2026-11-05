package org.tekfive.keep.vector

import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.UuidDataTable
import org.tekfive.keep.data.dataProperty
import org.tekfive.keep.migration.dynamic.CreateIndex
import org.tekfive.keep.migration.dynamic.DropIndex
import org.tekfive.keep.migration.dynamic.PostgresMigrationGenerator
import org.tekfive.keep.schema.KeepSchema
import org.tekfive.keep.schema.PostgresFreshInstallGenerator
import kotlin.math.sqrt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VectorRecord(var embedding: EmbeddingVector, var optional: EmbeddingVector?) : UuidData()

private const val VECTOR_SCHEMA = "keep_vector_foundation"

class VectorRecordTable(options: HnswIndexOptions?) : UuidDataTable<VectorRecord>("$VECTOR_SCHEMA.records") {
    val embedding = column(VectorRecord::embedding, dimensions = 3)
    val optional = column(VectorRecord::optional, dimensions = 3)
    init { options?.let { embedding.hnswIndex(options = it, name = "record_embedding_hnsw") } }
}

private class VectorFixture(options: HnswIndexOptions? = HnswIndexOptions()) : KeepSchema(VECTOR_SCHEMA) {
    val records = VectorRecordTable(options)
    override val extensions = listOf("vector")
    override val tables = listOf(records)
}

class VectorIntegrationTest {
    private lateinit var database: Database

    @BeforeTest fun setup() { database = VectorTestDatabase.connect() }
    @AfterTest fun cleanup() { transaction(database) { exec("DROP SCHEMA IF EXISTS $VECTOR_SCHEMA CASCADE") } }

    private fun install(fixture: VectorFixture) {
        transaction(database) { PostgresFreshInstallGenerator.plan(fixture).statements.forEach { exec(it) } }
    }

    @Test
    fun `property values round trip and equality drives dirty tracking`() {
        val fixture = VectorFixture()
        install(fixture)
        val vector = EmbeddingVector.of(1f, 2f, 3f)
        val record = VectorRecord(vector, null)
        transaction(database) { fixture.records.create(record) }
        assertEquals(VectorRecord::embedding, fixture.records.embedding.dataProperty)
        assertEquals(VectorRecord::optional, fixture.records.optional.dataProperty)
        transaction(database) {
            val loaded = fixture.records.getById(record.id)
            assertEquals(vector, loaded.embedding)
            assertNull(loaded.optional)
            assertFalse(loaded.isDirty)
            loaded.embedding = EmbeddingVector.of(1f, 2f, 3f)
            assertFalse(loaded.isDirty)
            loaded.embedding.toFloatArray()[0] = 100f
            assertFalse(loaded.isDirty)
            loaded.embedding = EmbeddingVector.of(4f, 5f, 6f)
            loaded.optional = vector
            assertEquals(setOf("embedding", "optional"), loaded.dirtyProperties)
            fixture.records.save(loaded)
            assertFalse(loaded.isDirty)
        }
        transaction(database) {
            val loaded = fixture.records.getById(record.id)
            assertEquals(EmbeddingVector.of(4f, 5f, 6f), loaded.embedding)
            assertEquals(vector, loaded.optional)
            exec("SELECT pg_typeof(embedding)::text FROM $VECTOR_SCHEMA.records") {
                assertTrue(it.next())
                assertEquals("vector", it.getString(1))
            }
        }
    }

    @Test
    fun `distance operators produce correct ordering and preserve SQL null`() {
        val fixture = VectorFixture()
        install(fixture)
        transaction(database) {
            val a = fixture.records.create(VectorRecord(EmbeddingVector.of(1f, 0f, 0f), null))
            val b = fixture.records.create(VectorRecord(EmbeddingVector.of(0f, 1f, 0f), null))
            val c = fixture.records.create(VectorRecord(EmbeddingVector.of(3f, 0f, 0f), null))
            val query = EmbeddingVector.of(1f, 0f, 0f)
            val cosine = fixture.records.embedding.cosineDistance(query)
            val l2 = fixture.records.embedding.l2Distance(query)
            val inner = fixture.records.embedding.negativeInnerProduct(query)
            val optional = fixture.records.optional.cosineDistance(query)
            val rows = fixture.records.select(fixture.records.id, cosine, l2, inner, optional)
                .orderBy(l2 to SortOrder.ASC).toList()
            assertEquals(listOf(a.id, b.id, c.id), rows.map { it[fixture.records.id] })
            assertEquals(0.0, rows[0][l2]!!, 1e-6)
            assertEquals(sqrt(2.0), rows[1][l2]!!, 1e-6)
            assertEquals(2.0, rows[2][l2]!!, 1e-6)
            assertEquals(0.0, rows[0][cosine]!!, 1e-6)
            assertEquals(1.0, rows[1][cosine]!!, 1e-6)
            assertEquals(-3.0, rows[2][inner]!!, 1e-6)
            assertTrue(rows.all { it[optional] == null })
        }
    }

    @Test
    fun `query values are bound as vectors rather than interpolated SQL`() {
        val fixture = VectorFixture()
        install(fixture)
        transaction(database) {
            fixture.records.create(VectorRecord(EmbeddingVector.of(1f, 2f, 3f), null))
            val query = EmbeddingVector.of(1.25f, 2.5f, -3.75f)
            val distance = fixture.records.embedding.l2Distance(query)
            val builder = QueryBuilder(true)
            distance.toQueryBuilder(builder)
            assertTrue(builder.toString().contains("?::vector(3)"), builder.toString())
            assertFalse(builder.toString().contains(query.toString()))
            assertEquals(query, builder.args.single().second)
            assertIs<VectorColumnType>(builder.args.single().first)
            assertTrue(fixture.records.select(distance).single()[distance]!! > 0.0)
        }
    }

    @Test
    fun `nearest cosine query uses HNSW while exact ordering bypasses it`() {
        val fixture = VectorFixture()
        install(fixture)
        transaction(database) {
            repeat(100) { index ->
                fixture.records.create(VectorRecord(EmbeddingVector.of(1f, index.toFloat(), 0f), null))
            }
            exec("ANALYZE $VECTOR_SCHEMA.records")
            exec("SET LOCAL enable_seqscan = off")
            val distance = fixture.records.embedding.cosineDistance(EmbeddingVector.of(1f, 0f, 0f))
            fun plan(exact: Boolean): String {
                val ordering = if (exact) distance.exactOrder() else distance
                val query = fixture.records.select(fixture.records.id, distance).orderBy(ordering to SortOrder.ASC).limit(5)
                return exec("EXPLAIN ${query.prepareSQL(this, prepared = false)}", explicitStatementType = StatementType.SELECT) {
                    buildList { while (it.next()) add(it.getString(1)) }.joinToString("\n")
                }!!
            }
            val approximate = plan(false)
            assertTrue(approximate.contains("record_embedding_hnsw"), approximate)
            val exact = plan(true)
            assertFalse(exact.contains("record_embedding_hnsw"), exact)
        }
    }

    @Test
    fun `migration adds and tunes HNSW index without rebuilding unchanged vectors`() {
        val initial = VectorFixture(options = null)
        install(initial)
        val record = transaction(database) { initial.records.create(VectorRecord(EmbeddingVector.of(1f, 2f, 3f), null)) }
        val indexed = VectorFixture()
        val add = PostgresMigrationGenerator.plan(database, indexed, true)
        assertEquals(1, add.statements.filterIsInstance<CreateIndex>().size)
        add.execute(database)
        val stable = PostgresMigrationGenerator.plan(database, indexed, true)
        assertTrue(stable.isEmpty, stable.sqlStatements.joinToString("\n"))
        val tuned = VectorFixture(HnswIndexOptions(m = 24, efConstruction = 100))
        val change = PostgresMigrationGenerator.plan(database, tuned, true)
        assertEquals(1, change.statements.filterIsInstance<DropIndex>().size)
        assertEquals(1, change.statements.filterIsInstance<CreateIndex>().size)
        change.execute(database)
        val converged = PostgresMigrationGenerator.plan(database, tuned, true)
        assertTrue(converged.isEmpty, converged.sqlStatements.joinToString("\n"))
        transaction(database) {
            assertEquals(record.embedding, tuned.records.getById(record.id).embedding)
            assertEquals(1L, tuned.records.selectAll().count())
        }
    }
}
