package org.tekfive.keep.schema

import org.tekfive.keep.vector.validateVectorDeclarations

/** Names of shared types and indexes must be unique across the schema, not just each table. */
internal fun KeepSchema.validateSharedDefinitions() {
    validateVectorDeclarations()
    orderedViews()
    require(types.map { it.name }.distinct().size == types.size) { "Duplicate schema type names" }
    val indexes = declaredPostgresObjects.filterIsInstance<PostgresIndexDefinition>()
    val uniqueKeys = declaredPostgresObjects.filterIsInstance<PostgresUniqueConstraintDefinition>()
    val indexNames = (indexes.map { it.name } + uniqueKeys.map { it.name } + tables.flatMap { it.indices.map { index -> index.indexName } })
        .map(::truncatePostgresIdentifier)
    require(indexNames.distinct().size == indexNames.size) { "Duplicate index names after PostgreSQL truncation in schema $schemaName" }
    val relations = tables.map { it.tableName.substringAfterLast('.').removeSurrounding("\"") } + declaredViews.map { it.name } + declaredSequenceNames
    val storedRelations = relations.map(::truncatePostgresIdentifier).toSet()
    require(indexNames.none { it in storedRelations }) { "Indexes cannot share names with tables, views, or sequences after PostgreSQL truncation" }
    require(types.none { it.name in relations.take(tables.size + views.size) }) { "Types cannot share names with tables or views" }
}
