package org.tekfive.keep.vector

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.alias
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tekfive.keep.data.IdentifiedData
import org.tekfive.keep.data.TypedDataTuple
import org.tekfive.keep.db.db
import org.tekfive.keep.db.dbConnection

/** Searches ready embeddings using the table's normal query scope. Lower distance means closer. */
fun <ID : Any, D : IdentifiedData<ID>> TypedDataTuple<ID, D>.searchSimilar(
    property: Column<out String?>,
    query: EmbeddingVector,
    profile: SemanticProfile? = null,
    limit: Int = 20,
    options: VectorSearchOptions = VectorSearchOptions(),
    filter: () -> Op<Boolean> = { Op.TRUE },
): List<SimilarityMatch<D>> {
    require(limit in 1..10000) { "Search limit must be between 1 and 10000" }
    val binding = semanticProperty(property, profile)
    binding.profile.validate(query)
    return db {
        withVectorOptions(options) {
            val store = binding.store
            val distanceExpression = store.embedding.distanceTo(query, binding.profile.metric)
            val distance = (if (options.mode == VectorSearchMode.EXACT) distanceExpression.exactOrder() else distanceExpression)
                .alias("keep_sem_${binding.key}_distance")
            val scoped = semanticSearchQuery()
            require(scoped.limit == null && scoped.offset == 0L && scoped.groupedByColumns.isEmpty() && scoped.distinctOn == null && scoped.having == null) {
                "Semantic search requires an unpaged record query without GROUP BY or DISTINCT ON"
            }
            val search = Query(scoped.set, scoped.where).withDistinct(scoped.distinct)
            search.adjustColumnSet { join(store, JoinType.INNER, onColumn = id, otherColumn = store.sourceId) }
            search.adjustSelect { previous -> select(previous.fields + distance) }
            search.andWhere { store.embedding.isNotNull() }
            search.andWhere { store.pending eq false }
            search.andWhere(filter)
            search.orderBy(distance, SortOrder.ASC)
                .limit(limit).map { row -> SimilarityMatch(map(row), checkNotNull(row[distance]), binding.profile) }
        }
    }
}

/** Generates the query vector outside a transaction, then executes the scoped database search. */
fun <ID : Any, D : IdentifiedData<ID>> TypedDataTuple<ID, D>.searchSimilar(
    property: Column<out String?>,
    query: String,
    providers: EmbeddingProviders,
    profile: SemanticProfile? = null,
    limit: Int = 20,
    options: VectorSearchOptions = VectorSearchOptions(),
    database: Database? = null,
    filter: () -> Op<Boolean> = { Op.TRUE },
): List<SimilarityMatch<D>> {
    check(TransactionManager.currentOrNull() == null) { "Generate query embeddings outside a database transaction; use the vector overload inside one" }
    require(query.isNotBlank()) { "Search text must not be blank" }
    require(limit in 1..10000) { "Search limit must be between 1 and 10000" }
    val binding = semanticProperty(property, profile)
    val vector = providers.get(binding.profile).embedQuery(query.trim())
    binding.profile.validate(vector)
    return transaction(database) { searchSimilar(property, vector, binding.profile, limit, options, filter) }
}

internal fun TypedDataTuple<*, *>.semanticProperty(column: Column<*>, profile: SemanticProfile?): SemanticProperty {
    require(column.table === this) { "Search property must belong to $tableName" }
    val matches = semanticProperties.filter { it.columnName == column.name && (profile == null || it.profile.fingerprint == profile.fingerprint) }
    require(matches.size == 1) { "Select exactly one declared semantic profile for $tableName.${column.name}" }
    return matches.single()
}

/** Restore transaction-local settings even when the caller catches a failed query. */
internal fun <T> withVectorOptions(options: VectorSearchOptions, block: () -> T): T {
    if (options.mode == VectorSearchMode.EXACT) return block()
    val connection = dbConnection()
    requireVectorDatabase(connection)
    connection.createStatement().use { it.execute("SELECT '[1]'::vector") }
    val savepoint = connection.setSavepoint()
    try {
        val desired = mapOf("hnsw.ef_search" to options.efSearch.toString(), "hnsw.iterative_scan" to "strict_order", "hnsw.max_scan_tuples" to options.maxScanTuples.toString())
        val previous = desired.mapValues { (key, value) ->
            val old = connection.prepareStatement("SELECT current_setting(?)").use { statement ->
                statement.setString(1, key)
                statement.executeQuery().use { it.next(); it.getString(1) }
            }
            connection.prepareStatement("SELECT set_config(?, ?, true)").use { statement ->
                statement.setString(1, key); statement.setString(2, value); statement.execute()
            }
            old
        }
        val result = block()
        previous.forEach { (key, value) ->
            connection.prepareStatement("SELECT set_config(?, ?, true)").use { statement ->
                statement.setString(1, key); statement.setString(2, value); statement.execute()
            }
        }
        connection.releaseSavepoint(savepoint)
        return result
    } catch (failure: Throwable) {
        try { connection.rollback(savepoint); connection.releaseSavepoint(savepoint) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
        throw failure
    }
}
