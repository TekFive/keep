package org.tekfive.keep.vector

import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.UuidDataTable
import org.tekfive.keep.data.column
import org.tekfive.keep.data.withAssociatedTables
import org.tekfive.keep.migration.dynamic.PostgresMigrationGenerator
import org.tekfive.keep.schema.AppSchema
import org.tekfive.keep.schema.PostgresFreshInstallGenerator
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SEMANTIC_SCHEMA = "keep_semantic_test"
private val semanticProfile = SemanticProfile("description-v1", 3, model = "test-model", index = HnswIndexOptions())
class SemanticDocument(var body: String?, var active: Boolean = true, var title: String = "") : UuidData()

class SemanticDocuments(profiles: List<SemanticProfile>, private val scoped: Boolean) : UuidDataTable<SemanticDocument>("$SEMANTIC_SCHEMA.documents") {
    val body = column(SemanticDocument::body).also { column -> profiles.forEach { column.semanticSearch(it) } }
    val active = column(SemanticDocument::active)
    val title = column(SemanticDocument::title)
    override fun createQuery(): Query = super.createQuery().also {
        if (scoped) it.andWhere { active eq true }
        it.withDistinct()
        it.orderBy(title, SortOrder.DESC)
    }
}

private class SemanticFixture(profiles: List<SemanticProfile> = listOf(semanticProfile), scoped: Boolean = true) : AppSchema(SEMANTIC_SCHEMA) {
    val documents = SemanticDocuments(profiles, scoped)
    override val tables = withAssociatedTables(listOf(documents))
    override val extensions = listOf("vector")
    override val sequences = emptyList<String>()
}

private class TestEmbeddingProvider(override val modelRevision: String = "1") : EmbeddingProvider {
    override val model = "test-model"
    var calls = 0
    var beforeReturn: (() -> Unit)? = null
    var invalid = false
    override fun embedDocuments(texts: List<String>): List<EmbeddingVector> {
        assertNull(TransactionManager.currentOrNull(), "Inference must run outside a transaction")
        calls++
        beforeReturn?.invoke()
        return texts.map { if (invalid) EmbeddingVector.of(1f) else encode(it) }
    }
    override fun embedQuery(text: String): EmbeddingVector {
        assertNull(TransactionManager.currentOrNull())
        return encode(text)
    }
    private fun encode(text: String) = when {
        "access" in text -> EmbeddingVector.of(1f, 0f, 0f)
        "safety" in text -> EmbeddingVector.of(0f, 1f, 0f)
        else -> EmbeddingVector.of(0f, 0f, 1f)
    }
}

class SemanticSearchIntegrationTest {
    private lateinit var database: Database
    @BeforeTest fun setup() {
        database = VectorTestDatabase.connect()
        transaction(database) { database.dialectMetadata.resetCaches() }
    }
    @AfterTest fun cleanup() { transaction(database) { exec("DROP SCHEMA IF EXISTS $SEMANTIC_SCHEMA CASCADE") } }

    private fun install(fixture: SemanticFixture) = transaction(database) {
        PostgresFreshInstallGenerator.plan(fixture).statements.forEach { exec(it) }
    }

    @Test
    fun `fresh install indexes properties and preserves query scope filters and distance ordering`() {
        val fixture = SemanticFixture()
        install(fixture)
        val provider = TestEmbeddingProvider()
        val providers = EmbeddingProviders().register(semanticProfile, provider)
        val indexer = SemanticIndexer(fixture, database, providers)
        transaction(database) {
            fixture.documents.create(SemanticDocument("access", title = "a"))
            fixture.documents.create(SemanticDocument("safety", title = "z"))
            fixture.documents.create(SemanticDocument("access", active = false))
            fixture.documents.create(SemanticDocument(null))
            fixture.documents.create(SemanticDocument("   "))
        }
        val batch = indexer.processBatch(fixture.documents.body)
        assertEquals(3, batch.published)
        assertEquals(SemanticIndexStatus(3, 0, 0, 2, 0), indexer.status(fixture.documents.body))
        val matches = fixture.documents.searchSimilar(fixture.documents.body, "access", providers, database = database)
        assertEquals(listOf("access", "safety"), matches.map { it.record.body })
        assertEquals(0.0, matches.first().distance, 0.00001)
        transaction(database) {
            val filtered = fixture.documents.searchSimilar(fixture.documents.body, EmbeddingVector.of(1f, 0f, 0f), filter = { fixture.documents.title eq "z" })
            assertEquals(listOf("safety"), filtered.map { it.record.body })
            assertFailsWith<IllegalStateException> { fixture.documents.searchSimilar(fixture.documents.body, "access", providers) }
            exec("SELECT '[1]'::vector")
            val before = exec("SELECT current_setting('hnsw.ef_search')") { it.next(); it.getString(1) }
            val approximate = fixture.documents.searchSimilar(fixture.documents.body, EmbeddingVector.of(1f, 0f, 0f), options = VectorSearchOptions(VectorSearchMode.APPROXIMATE, efSearch = 80))
            assertEquals(listOf("access", "safety"), approximate.map { it.record.body })
            val after = exec("SELECT current_setting('hnsw.ef_search')") { it.next(); it.getString(1) }
            assertEquals(before, after)
        }
        val plan = PostgresMigrationGenerator.plan(database, fixture, true)
        assertTrue(plan.isEmpty, plan.sqlStatements.joinToString("\n"))
    }

    @Test
    fun `updates invalidate atomically while rollbacks and unrelated changes retain embeddings`() {
        val fixture = SemanticFixture()
        install(fixture)
        val providers = EmbeddingProviders().register(semanticProfile, TestEmbeddingProvider())
        val indexer = SemanticIndexer(fixture, database, providers)
        transaction(database) { fixture.documents.create(SemanticDocument("access")) }
        indexer.processBatch(fixture.documents.body)
        transaction(database) { exec("UPDATE $SEMANTIC_SCHEMA.documents SET title = 'changed'") }
        assertEquals(1, indexer.status(fixture.documents.body).ready)
        transaction(database) { exec("UPDATE $SEMANTIC_SCHEMA.documents SET body = 'safety'"); rollback() }
        assertEquals(1, indexer.status(fixture.documents.body).ready)
        transaction(database) { exec("UPDATE $SEMANTIC_SCHEMA.documents SET body = 'safety'") }
        assertEquals(1, indexer.status(fixture.documents.body).pending)
        transaction(database) { assertTrue(fixture.documents.searchSimilar(fixture.documents.body, EmbeddingVector.of(1f, 0f, 0f)).isEmpty()) }
        indexer.processBatch(fixture.documents.body)
        transaction(database) { exec("UPDATE $SEMANTIC_SCHEMA.documents SET body = NULL") }
        assertEquals(SemanticIndexStatus(0, 0, 0, 1, 0), indexer.status(fixture.documents.body))
    }

    @Test
    fun `worker discards edits and delete reinsert results even when source UUID is reused`() {
        for (reuseId in listOf(false, true)) {
            val fixture = SemanticFixture()
            install(fixture)
            val provider = TestEmbeddingProvider()
            val indexer = SemanticIndexer(fixture, database, EmbeddingProviders().register(semanticProfile, provider))
            val id = UUID.randomUUID()
            transaction(database) { fixture.documents.create(SemanticDocument("access"), id) }
            provider.beforeReturn = {
                transaction(database) {
                    if (reuseId) {
                        exec("DELETE FROM $SEMANTIC_SCHEMA.documents")
                        fixture.documents.create(SemanticDocument("safety"), id)
                    } else exec("UPDATE $SEMANTIC_SCHEMA.documents SET body = 'safety'")
                }
            }
            assertEquals(EmbeddingBatchResult(1, 0, 1, 0), indexer.processBatch(fixture.documents.body))
            provider.beforeReturn = null
            assertEquals(1, indexer.processBatch(fixture.documents.body).published)
            transaction(database) {
                val result = fixture.documents.searchSimilar(fixture.documents.body, EmbeddingVector.of(0f, 1f, 0f)).single()
                assertEquals("safety", result.record.body)
                assertEquals(0.0, result.distance, 0.00001)
                exec("DELETE FROM $SEMANTIC_SCHEMA.documents")
            }
            assertEquals(SemanticIndexStatus(0, 0, 0, 0, 0), indexer.status(fixture.documents.body))
            cleanup()
        }
    }

    @Test
    fun `leases prevent duplicate work and reject a superseded worker`() {
        val fixture = SemanticFixture()
        install(fixture)
        val first = TestEmbeddingProvider()
        val indexer = SemanticIndexer(fixture, database, EmbeddingProviders().register(semanticProfile, first))
        val second = SemanticIndexer(fixture, database, EmbeddingProviders().register(semanticProfile, TestEmbeddingProvider()))
        transaction(database) { fixture.documents.create(SemanticDocument("access")) }
        first.beforeReturn = {
            assertEquals(0, second.processBatch(fixture.documents.body).claimed)
            transaction(database) {
                val table = fixture.documents.semanticProperties.single().store.tableName
                exec("UPDATE $table SET lease_until = 0")
            }
            assertEquals(1, second.processBatch(fixture.documents.body).published)
        }
        assertEquals(1, indexer.processBatch(fixture.documents.body).discarded)
        assertEquals(1, indexer.status(fixture.documents.body).ready)
    }

    @Test
    fun `failed provider output is retriable and never becomes searchable`() {
        val fixture = SemanticFixture()
        install(fixture)
        val provider = TestEmbeddingProvider().apply { invalid = true }
        val indexer = SemanticIndexer(fixture, database, EmbeddingProviders().register(semanticProfile, provider), maxAttempts = 1, retryDelayMillis = 0)
        transaction(database) { fixture.documents.create(SemanticDocument("access")) }
        assertFailsWith<IllegalArgumentException> { indexer.processBatch(fixture.documents.body) }
        assertEquals(1, indexer.status(fixture.documents.body).failed)
        assertEquals(0, indexer.processBatch(fixture.documents.body).claimed)
        assertEquals(1, indexer.retryFailed(fixture.documents.body))
        provider.invalid = false
        assertEquals(1, indexer.processBatch(fixture.documents.body).published)
    }

    @Test
    fun `migration adds semantic storage and bounded backfill covers preexisting rows`() {
        val plain = SemanticFixture(emptyList())
        install(plain)
        transaction(database) { repeat(5) { plain.documents.create(SemanticDocument(if (it == 0) null else "access")) } }
        val fixture = SemanticFixture()
        PostgresMigrationGenerator.plan(database, fixture, true).execute(database)
        val indexer = SemanticIndexer(fixture, database, EmbeddingProviders().register(semanticProfile, TestEmbeddingProvider()))
        assertEquals(5, indexer.status(fixture.documents.body).missing)
        assertEquals(listOf(2, 2, 1, 0), List(4) { indexer.backfill(fixture.documents.body, batchSize = 2) })
        assertEquals(4, indexer.processBatch(fixture.documents.body).published)
        assertEquals(SemanticIndexStatus(4, 0, 0, 1, 0), indexer.status(fixture.documents.body))
        val plan = PostgresMigrationGenerator.plan(database, fixture, true)
        assertTrue(plan.isEmpty, plan.sqlStatements.joinToString("\n"))
    }

    @Test
    fun `profiles coexist during cutover and migration removes obsolete triggers before storage`() {
        val initial = SemanticFixture()
        install(initial)
        transaction(database) { initial.documents.create(SemanticDocument("access")) }
        val next = semanticProfile.copy(id = "description-v2", modelRevision = "2")
        val rollout = SemanticFixture(listOf(semanticProfile, next))
        PostgresMigrationGenerator.plan(database, rollout, true).execute(database)
        val providers = EmbeddingProviders().register(semanticProfile, TestEmbeddingProvider()).register(next, TestEmbeddingProvider("2"))
        val indexer = SemanticIndexer(rollout, database, providers)
        indexer.backfill(rollout.documents.body, next)
        indexer.processBatch(rollout.documents.body, next)
        val final = SemanticFixture(listOf(next))
        val plan = PostgresMigrationGenerator.plan(database, final, false)
        val dropTrigger = plan.sqlStatements.indexOfFirst { it.startsWith("DROP TRIGGER") }
        val dropTable = plan.sqlStatements.indexOfFirst { it.startsWith("DROP TABLE") }
        assertTrue(dropTrigger >= 0 && dropTable > dropTrigger, plan.sqlStatements.joinToString("\n"))
        plan.execute(database)
        transaction(database) { exec("UPDATE $SEMANTIC_SCHEMA.documents SET body = 'safety'") }
        val finalIndexer = SemanticIndexer(final, database, providers)
        assertEquals(1, finalIndexer.processBatch(final.documents.body).published)
        val empty = PostgresMigrationGenerator.plan(database, final, false)
        assertTrue(empty.isEmpty, empty.sqlStatements.joinToString("\n"))
    }

    @Test
    fun `AppSchema creates semantic triggers and supporting storage`() {
        val fixture = SemanticFixture()
        transaction(database) {
            maxAttempts = 1
            exec("CREATE SCHEMA $SEMANTIC_SCHEMA")
            exec("SET LOCAL search_path TO $SEMANTIC_SCHEMA, public")
            fixture.create()
            fixture.documents.create(SemanticDocument("access"))
        }
        val indexer = SemanticIndexer(fixture, database, EmbeddingProviders().register(semanticProfile, TestEmbeddingProvider()))
        assertEquals(1, indexer.processBatch(fixture.documents.body).published)
    }
}
