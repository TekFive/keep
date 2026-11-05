package org.tekfive.keep.vector

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.Table
import org.tekfive.keep.data.TypedDataTuple
import org.tekfive.keep.data.standardColumnName
import org.tekfive.keep.data.withDataProperty
import org.tekfive.keep.schema.PostgresIndexKey
import org.tekfive.keep.schema.PostgresTableObject
import org.tekfive.keep.schema.postgresObjects
import kotlin.reflect.KProperty1

class VectorColumnType(val dimensions: Int) : ColumnType<EmbeddingVector>() {
    init { require(dimensions in 1..16000) { "Vector dimensions must be between 1 and 16000" } }
    override fun sqlType(): String = "vector($dimensions)"
    override fun parameterMarker(value: EmbeddingVector?): String = "?::vector($dimensions)"
    override fun valueFromDB(value: Any): EmbeddingVector =
        (if (value is EmbeddingVector) value else EmbeddingVector.parse(value.toString())).also(::validate)
    override fun notNullValueToDB(value: EmbeddingVector): Any = value.also(::validate).toString()
    override fun nonNullValueToString(value: EmbeddingVector): String = "'${value.also(::validate)}'::vector($dimensions)"
    private fun validate(value: EmbeddingVector) {
        require(value.dimensions == dimensions) { "Expected $dimensions vector components, got ${value.dimensions}" }
    }
}

fun Table.embeddingVector(name: String, dimensions: Int): Column<EmbeddingVector> = registerColumn(name, VectorColumnType(dimensions))

@JvmName("columnEmbeddingVector")
fun <D> Table.column(property: KProperty1<D, EmbeddingVector>, dimensions: Int, name: String = property.standardColumnName()): Column<EmbeddingVector> =
    embeddingVector(name, dimensions).withDataProperty(property)

@JvmName("columnNullableEmbeddingVector")
fun <D> Table.column(property: KProperty1<D, EmbeddingVector?>, dimensions: Int, name: String = property.standardColumnName()): Column<EmbeddingVector?> =
    embeddingVector(name, dimensions).nullable().withDataProperty(property)

data class HnswIndexOptions(val m: Int = 16, val efConstruction: Int = 64, val concurrently: Boolean = false) {
    init {
        require(m in 2..100) { "HNSW m must be between 2 and 100" }
        require(efConstruction in 4..1000 && efConstruction >= 2 * m) { "HNSW efConstruction must be 4..1000 and at least twice m" }
    }
}

/** Declares an optional approximate index; exact queries remain available. */
fun <T : EmbeddingVector?> Column<T>.hnswIndex(
    metric: VectorMetric = VectorMetric.COSINE,
    options: HnswIndexOptions = HnswIndexOptions(),
    name: String = "keep_vec_${vectorDigest(table.tableName + ":" + this.name + ":" + metric.name)}",
): Column<T> = apply {
    val owner = table as? TypedDataTuple<*, *> ?: error("hnswIndex requires a KEEP table; plain tables can declare postgresObjects indexes")
    owner.columnPostgresObjects += hnswObjects(this, metric, options, name)
}

internal fun hnswObjects(column: Column<*>, metric: VectorMetric, options: HnswIndexOptions, name: String): List<PostgresTableObject> {
    val type = column.columnType as? VectorColumnType ?: error("HNSW requires a vector column")
    require(type.dimensions <= 2000) { "HNSW vector indexes support at most 2000 dimensions" }
    return column.table.postgresObjects {
        index(name, listOf(PostgresIndexKey.ColumnKey(column, operatorClass = metric.operatorClass)), method = "hnsw",
            storageParameters = mapOf("m" to options.m, "ef_construction" to options.efConstruction), concurrently = options.concurrently)
    }
}

internal fun vectorDigest(value: String): String = java.security.MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).take(16).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
