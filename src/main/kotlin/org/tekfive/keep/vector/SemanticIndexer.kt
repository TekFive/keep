package org.tekfive.keep.vector

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tekfive.keep.data.TypedDataTuple
import org.tekfive.keep.db.dbConnection
import org.tekfive.keep.schema.KeepSchema
import org.tekfive.keep.schema.PostgresRenderContext
import java.util.UUID

data class EmbeddingBatchResult(val claimed: Int, val published: Int, val discarded: Int, val failed: Int)
data class SemanticIndexStatus(val ready: Long, val pending: Long, val failed: Long, val empty: Long, val missing: Long)

/** Processes durable, trigger-created work. Inference runs without holding a transaction or row locks. */
class SemanticIndexer(
    val schema: KeepSchema,
    private val database: Database,
    private val providers: EmbeddingProviders,
    val maxAttempts: Int = 5,
    private val leaseMillis: Long = 300000,
    private val retryDelayMillis: Long = 30000,
) {
    init { require(maxAttempts > 0); require(leaseMillis > 0); require(retryDelayMillis >= 0) }
    private val context = PostgresRenderContext(schema.schemaName)

    /** Adds a bounded batch of pre-existing rows; call until zero. Existing revision state is preserved. */
    fun backfill(property: Column<out String?>, profile: SemanticProfile? = null, batchSize: Int = 1000): Int {
        val binding = binding(property, profile)
        require(batchSize in 1..10000)
        val source = context.tableName(binding.source)
        val store = context.tableName(binding.store)
        val id = context.identifier(binding.source.id.name)
        val text = context.identifier(binding.columnName)
        return transaction(database) {
            requireVectorDatabase(dbConnection())
            dbConnection().prepareStatement("""
                INSERT INTO $store (source_id, source_text, revision, pending)
                SELECT src.$id, src.$text, gen_random_uuid(), NULLIF(btrim(src.$text), '') IS NOT NULL
                FROM $source src WHERE NOT EXISTS (SELECT 1 FROM $store work WHERE work.source_id = src.$id)
                ORDER BY src.$id LIMIT ? ON CONFLICT (source_id) DO NOTHING
            """.trimIndent()).use { it.setInt(1, batchSize); it.executeUpdate() }
        }
    }

    fun processBatch(
        property: Column<out String?>,
        profile: SemanticProfile? = null,
        batchSize: Int = 100,
        checkIn: () -> Unit = {},
    ): EmbeddingBatchResult {
        check(TransactionManager.currentOrNull() == null) { "Embedding inference cannot run inside a database transaction" }
        require(batchSize in 1..1000)
        val binding = binding(property, profile)
        val provider = providers.get(binding.profile)
        val token = UUID.randomUUID()
        val claims = claim(binding, token, batchSize)
        if (claims.isEmpty()) return EmbeddingBatchResult(0, 0, 0, 0)
        val nonblank = claims.filter { !it.text.isNullOrBlank() }
        val embeddings: Map<Any, EmbeddingVector>
        try {
            checkIn()
            val vectors = if (nonblank.isEmpty()) emptyList() else provider.embedDocuments(nonblank.map { it.text!!.trim() })
            require(vectors.size == nonblank.size) { "Embedding provider returned the wrong number of vectors" }
            vectors.forEach(binding.profile::validate)
            embeddings = nonblank.map { it.id }.zip(vectors).toMap()
            checkIn()
        } catch (failure: Exception) {
            failClaims(binding, claims, token, failure)
            throw failure
        }
        var published = 0
        transaction(database) {
            val table = context.tableName(binding.store)
            dbConnection().prepareStatement("""
                UPDATE $table SET embedding = ?::vector(${binding.profile.dimensions}), pending = false,
                    indexed_at = (extract(epoch FROM clock_timestamp()) * 1000)::bigint,
                    lease_token = NULL, lease_until = NULL, last_error = NULL
                WHERE source_id = ? AND revision = ? AND lease_token = ?
            """.trimIndent()).use { statement ->
                claims.forEach { claim ->
                    statement.setString(1, embeddings[claim.id]?.toString())
                    statement.setObject(2, claim.id); statement.setObject(3, claim.revision); statement.setObject(4, token)
                    published += statement.executeUpdate()
                }
            }
        }
        return EmbeddingBatchResult(claims.size, published, claims.size - published, 0)
    }

    /** Releases failed, exhausted work for another bounded attempt cycle. Active leases are preserved. */
    fun retryFailed(property: Column<out String?>, profile: SemanticProfile? = null, batchSize: Int = 1000): Int {
        require(batchSize in 1..10000)
        val table = context.tableName(binding(property, profile).store)
        return transaction(database) {
            dbConnection().prepareStatement("""
                UPDATE $table SET attempts = 0, last_error = NULL, lease_token = NULL, lease_until = NULL
                WHERE source_id IN (SELECT source_id FROM $table WHERE pending AND attempts >= ?
                    AND (lease_until IS NULL OR lease_until <= (extract(epoch FROM clock_timestamp()) * 1000)::bigint)
                    ORDER BY source_id LIMIT ? FOR UPDATE SKIP LOCKED)
            """.trimIndent()).use { it.setInt(1, this@SemanticIndexer.maxAttempts); it.setInt(2, batchSize); it.executeUpdate() }
        }
    }

    fun status(property: Column<out String?>, profile: SemanticProfile? = null): SemanticIndexStatus {
        val binding = binding(property, profile)
        val table = context.tableName(binding.store)
        val source = context.tableName(binding.source)
        val id = context.identifier(binding.source.id.name)
        return transaction(database) {
            dbConnection().prepareStatement("""
                SELECT count(*) FILTER (WHERE work.embedding IS NOT NULL),
                       count(*) FILTER (WHERE work.pending AND (work.attempts < ? OR
                           (work.lease_token IS NOT NULL AND work.lease_until > (extract(epoch FROM clock_timestamp()) * 1000)::bigint))),
                       count(*) FILTER (WHERE work.pending AND work.attempts >= ? AND
                           (work.lease_token IS NULL OR work.lease_until <= (extract(epoch FROM clock_timestamp()) * 1000)::bigint)),
                       count(*) FILTER (WHERE NOT work.pending AND work.embedding IS NULL),
                       count(*) FILTER (WHERE work.source_id IS NULL)
                FROM $source src LEFT JOIN $table work ON work.source_id = src.$id
            """.trimIndent()).use { statement ->
                statement.setInt(1, this@SemanticIndexer.maxAttempts); statement.setInt(2, this@SemanticIndexer.maxAttempts)
                statement.executeQuery().use { it.next(); SemanticIndexStatus(it.getLong(1), it.getLong(2), it.getLong(3), it.getLong(4), it.getLong(5)) }
            }
        }
    }

    internal fun binding(property: Column<*>, profile: SemanticProfile?): SemanticProperty {
        val owner = property.table as? TypedDataTuple<*, *> ?: error("Expected a KEEP property")
        require(schema.tables.any { it === owner }) { "Source table is not part of the indexer's schema" }
        val binding = owner.semanticProperty(property, profile)
        require(schema.tables.any { it === binding.store }) { "Include semantic tables with withAssociatedTables" }
        return binding
    }

    private fun claim(binding: SemanticProperty, token: UUID, batchSize: Int): List<Claim> = transaction(database) {
        val table = context.tableName(binding.store)
        val claims = dbConnection().prepareStatement("""
            SELECT work.source_id, work.revision, work.source_text FROM $table work
            WHERE work.pending AND work.attempts < ?
                AND (work.lease_until IS NULL OR work.lease_until <= (extract(epoch FROM clock_timestamp()) * 1000)::bigint)
            ORDER BY work.source_id LIMIT ? FOR UPDATE OF work SKIP LOCKED
        """.trimIndent()).use { statement ->
            statement.setInt(1, this@SemanticIndexer.maxAttempts); statement.setInt(2, batchSize)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(Claim(rows.getObject(1), rows.getObject(2, UUID::class.java), rows.getString(3))) }
            }
        }
        dbConnection().prepareStatement("""
            UPDATE $table SET lease_token = ?, lease_until = (extract(epoch FROM clock_timestamp()) * 1000)::bigint + ?,
                attempts = attempts + 1 WHERE source_id = ?
        """.trimIndent()).use { statement ->
            claims.forEach {
                statement.setObject(1, token); statement.setLong(2, leaseMillis); statement.setObject(3, it.id); statement.executeUpdate()
            }
        }
        claims
    }

    private fun failClaims(binding: SemanticProperty, claims: List<Claim>, token: UUID, failure: Exception) {
        try {
            transaction(database) {
                dbConnection().prepareStatement("""
                    UPDATE ${context.tableName(binding.store)} SET lease_token = NULL,
                        lease_until = (extract(epoch FROM clock_timestamp()) * 1000)::bigint + ?, last_error = ?
                    WHERE source_id = ? AND revision = ? AND lease_token = ?
                """.trimIndent()).use { statement ->
                    claims.forEach {
                        statement.setLong(1, retryDelayMillis)
                        statement.setString(2, failure.javaClass.name)
                        statement.setObject(3, it.id); statement.setObject(4, it.revision); statement.setObject(5, token)
                        statement.executeUpdate()
                    }
                }
            }
        } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
    }

    private data class Claim(val id: Any, val revision: UUID, val text: String?)
}
