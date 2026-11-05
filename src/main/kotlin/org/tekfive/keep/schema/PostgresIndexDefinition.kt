package org.tekfive.keep.schema

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.tekfive.keep.migration.dynamic.CreateIndex
import org.tekfive.keep.migration.dynamic.IndexDefinition
import org.tekfive.keep.migration.dynamic.QualifiedName
import org.tekfive.keep.migration.dynamic.SqlExpression

/** A column or trusted SQL expression, with explicit PostgreSQL ordering. */
sealed interface PostgresIndexKey {
    val order: SortOrder?
    val operatorClass: String?
    data class ColumnKey(
        val column: Column<*>, override val order: SortOrder? = null, override val operatorClass: String? = null,
    ) : PostgresIndexKey {
        init { validateOperatorClass(operatorClass) }
    }
    data class ExpressionKey(
        val expression: SqlExpression, override val order: SortOrder? = null, override val operatorClass: String? = null,
    ) : PostgresIndexKey {
        init { validateOperatorClass(operatorClass) }
    }
}

fun Column<*>.indexKey(order: SortOrder? = null, operatorClass: String? = null): PostgresIndexKey =
    PostgresIndexKey.ColumnKey(this, order, operatorClass)

private fun validateOperatorClass(name: String?) {
    if (name == null) return
    require(name.isNotBlank() && '\u0000' !in name && '.' !in name && name.toByteArray(Charsets.UTF_8).size <= 63) {
        "Index operator class must be a nonblank unqualified PostgreSQL identifier of at most 63 bytes"
    }
}

/** Desired index structure. Expressions and predicates use unqualified column names. */
class PostgresIndexDefinition internal constructor(
    override val name: String,
    override val table: Table,
    val keys: List<PostgresIndexKey>,
    val unique: Boolean,
    val method: String,
    val include: List<Column<*>>,
    val predicate: SqlExpression?,
    val nullsNotDistinct: Boolean,
    val storageParameters: Map<String, Int> = emptyMap(),
    val concurrently: Boolean = false,
) : PostgresTableObject {
    internal fun definition(context: PostgresRenderContext): IndexDefinition {
        require(!nullsNotDistinct || context.targetVersion.major >= 15) { "NULLS NOT DISTINCT requires PostgreSQL 15+" }
        return IndexDefinition(
            QualifiedName(name, context.schemaName),
            QualifiedName(table.tableName.substringAfterLast('.').removeSurrounding("\""), context.schemaName),
            keys.map { key ->
                val expression = when (key) {
                    is PostgresIndexKey.ColumnKey -> context.identifier(key.column.name)
                    is PostgresIndexKey.ExpressionKey -> "(${key.expression.text})"
                }
                SqlExpression(expression + (key.operatorClass?.let { " ${context.identifier(it)}" } ?: "") +
                    (key.order?.let { " ${it.name.replace('_', ' ')}" } ?: ""))
            }, unique, method, include.map { it.nameUnquoted() }, predicate, nullsNotDistinct, storageParameters,
        )
    }
    override fun createStatements(context: PostgresRenderContext): List<String> = listOf(CreateIndex(definition(context)).toSql())
}
