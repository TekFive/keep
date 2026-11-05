package org.tekfive.keep.vector

import org.jetbrains.exposed.v1.core.DoubleColumnType
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.QueryParameter

/** SQL NULL stays null; INNER_PRODUCT returns negative inner product for ascending index scans. */
fun Expression<out EmbeddingVector?>.distanceTo(query: EmbeddingVector, metric: VectorMetric = VectorMetric.COSINE): ExpressionWithColumnType<Double?> {
    metric.validate(query)
    val dimensions = ((this as? ExpressionWithColumnType<*>)?.columnType as? VectorColumnType)?.dimensions
    require(dimensions == null || dimensions == query.dimensions) { "Query vector dimensions do not match the column" }
    return object : ExpressionWithColumnType<Double?>() {
        override val columnType = DoubleColumnType().apply { nullable = true }
        override fun toQueryBuilder(queryBuilder: QueryBuilder) {
            queryBuilder.append("(").append(this@distanceTo).append(" ${metric.operator} ").append(QueryParameter(query, VectorColumnType(query.dimensions))).append(")")
        }
    }
}

fun Expression<out EmbeddingVector?>.cosineDistance(query: EmbeddingVector) = distanceTo(query, VectorMetric.COSINE)
fun Expression<out EmbeddingVector?>.l2Distance(query: EmbeddingVector) = distanceTo(query, VectorMetric.L2)
fun Expression<out EmbeddingVector?>.negativeInnerProduct(query: EmbeddingVector) = distanceTo(query, VectorMetric.INNER_PRODUCT)

/** The added arithmetic deliberately prevents an approximate distance-operator index scan. */
internal fun Expression<Double?>.exactOrder(): Expression<Double?> = object : Expression<Double?>() {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) { queryBuilder.append("(").append(this@exactOrder).append(" + 0.0)") }
}
