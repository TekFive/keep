package org.tekfive.keep.vector

import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.data.Data
import org.tekfive.keep.data.DataTable
import org.tekfive.keep.data.column
import org.tekfive.keep.data.withAssociatedTables
import org.tekfive.keep.job.JobCompleted
import org.tekfive.keep.job.JobContext
import org.tekfive.keep.job.JobLogger
import org.tekfive.keep.migration.dynamic.PostgresMigrationGenerator
import org.tekfive.keep.schema.KeepSchema
import org.tekfive.keep.schema.PostgresFreshInstallGenerator
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val LONG_SEMANTIC_SCHEMA = "keep_semantic_long"
private val longProfile = SemanticProfile("body's-search-v1", 2, VectorMetric.L2, model = "length-model")

class LongSemanticDocument(var body: String?) : Data()

class LongSemanticDocuments : DataTable<LongSemanticDocument>(
    "$LONG_SEMANTIC_SCHEMA.documents", "$LONG_SEMANTIC_SCHEMA.document_ids",
) {
    val body = column(LongSemanticDocument::body, name = "body text").semanticSearch(longProfile)
}

private class LongSemanticSchema : KeepSchema(LONG_SEMANTIC_SCHEMA) {
    val documents = LongSemanticDocuments()
    override val tables = withAssociatedTables(listOf(documents))
    override val extensions = listOf("vector")
    override val sequenceNames = listOf("document_ids")
}

private class LongSemanticProvider : EmbeddingProvider {
    override val model = longProfile.model
    override val modelRevision = longProfile.modelRevision
    override fun embedDocuments(texts: List<String>): List<EmbeddingVector> {
        assertNull(TransactionManager.currentOrNull())
        return texts.map { EmbeddingVector.of(it.length.toFloat(), 1f) }
    }
    override fun embedQuery(text: String): EmbeddingVector {
        assertNull(TransactionManager.currentOrNull())
        return EmbeddingVector.of(text.length.toFloat(), 1f)
    }
}

private class SemanticJobContext : JobContext {
    override val jobId = 1L
    override val startedAt = System.currentTimeMillis()
    override val type = "semantic-test"
    override val createdAt = startedAt
    override val attempt = 1
    override val maxRetries = 3
    override val estimatedRuntimeSeconds: Int? = null
    override val details: JsonObject? = null
    override val log: JobLogger get() = error("The semantic indexing job does not log through this context")
    var checkIns = 0
    override fun checkIn(now: Long) { checkIns++ }
    override fun updateDetails(details: JsonObject) = Unit
}

class SemanticLongIntegrationTest {
    private lateinit var database: Database

    @BeforeTest fun setup() { database = VectorTestDatabase.connect() }
    @AfterTest fun cleanup() { transaction(database) { exec("DROP SCHEMA IF EXISTS $LONG_SEMANTIC_SCHEMA CASCADE") } }

    private fun install(schema: LongSemanticSchema) {
        transaction(database) { PostgresFreshInstallGenerator.plan(schema).statements.forEach { exec(it) } }
    }

    @Test
    fun `Long IDs and quoted property names support search invalidation and cascading deletion`() {
        val schema = LongSemanticSchema()
        install(schema)
        val providers = EmbeddingProviders().register(longProfile, LongSemanticProvider())
        val indexer = SemanticIndexer(schema, database, providers)
        val id = transaction(database) { schema.documents.create(LongSemanticDocument("access")).id }
        assertEquals(1, indexer.processBatch(schema.documents.body).published)
        val initial = schema.documents.searchSimilar(schema.documents.body, "access", providers, database = database).single()
        assertEquals(id, initial.record.id)
        assertEquals(0.0, initial.distance, 1e-8)
        transaction(database) {
            exec("UPDATE $LONG_SEMANTIC_SCHEMA.documents SET \"body text\" = 'safety note' WHERE id = $id")
            assertTrue(schema.documents.searchSimilar(schema.documents.body, EmbeddingVector.of(6f, 1f)).isEmpty())
        }
        assertEquals(1, indexer.processBatch(schema.documents.body).published)
        val updated = schema.documents.searchSimilar(schema.documents.body, "safety note", providers, database = database).single()
        assertEquals("safety note", updated.record.body)
        assertEquals(id, updated.record.id)
        transaction(database) { exec("DELETE FROM $LONG_SEMANTIC_SCHEMA.documents WHERE id = $id") }
        assertEquals(SemanticIndexStatus(0, 0, 0, 0, 0), indexer.status(schema.documents.body))
        val stable = PostgresMigrationGenerator.plan(database, schema, true)
        assertTrue(stable.isEmpty, stable.sqlStatements.joinToString("\n"))
    }

    @Test
    fun `SemanticIndexJobSpec executes bounded batches with checkins and completion counts`() {
        val schema = LongSemanticSchema()
        install(schema)
        val indexer = SemanticIndexer(schema, database, EmbeddingProviders().register(longProfile, LongSemanticProvider()))
        transaction(database) {
            schema.documents.create(LongSemanticDocument("first"))
            schema.documents.create(LongSemanticDocument("second"))
            schema.documents.create(LongSemanticDocument(null))
        }
        val spec = SemanticIndexJobSpec(indexer, schema.documents.body, batchSize = 1, maxConcurrentJobs = 2)
        val context = SemanticJobContext()
        val job = spec.createJob()
        val first = assertIs<JobCompleted>(job.execute(context))
        assertEquals(1L, first.processedCount)
        assertEquals(1L, first.totalCount)
        assertEquals(2, context.checkIns)
        val second = assertIs<JobCompleted>(job.execute(context))
        assertEquals(1L, second.processedCount)
        assertEquals(4, context.checkIns)
        val empty = assertIs<JobCompleted>(job.execute(context))
        assertEquals(0L, empty.processedCount)
        assertEquals(0L, empty.totalCount)
        assertEquals(SemanticIndexStatus(2, 0, 0, 1, 0), indexer.status(schema.documents.body))
        assertEquals(2, spec.maxConcurrentJobs)
        assertEquals(3, spec.maxRetriesOnFailure)
        assertEquals(spec.jobTypeIdentifier, SemanticIndexJobSpec(indexer, schema.documents.body).jobTypeIdentifier)
    }
}
