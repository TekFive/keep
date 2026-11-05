package org.tekfive.keep.vector

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.java.UUIDColumnType
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.tekfive.keep.data.DataTable
import org.tekfive.keep.data.DataTableSchema
import org.tekfive.keep.data.TypedDataTuple
import org.tekfive.keep.data.UuidDataTable
import org.tekfive.keep.schema.PostgresRenderContext
import org.tekfive.keep.schema.PostgresTableObject
import org.tekfive.keep.schema.PostgresTriggerEvent
import org.tekfive.keep.schema.postgresObjects

/** Marks a text property for asynchronous semantic indexing. Include withAssociatedTables in the schema. */
fun <T : String?> Column<T>.semanticSearch(profile: SemanticProfile): Column<T> = apply {
    require(table is DataTable<*> || table is UuidDataTable<*>) { "semanticSearch requires a writable KEEP table" }
    require(columnType is TextColumnType || columnType is VarCharColumnType) { "semanticSearch requires unencrypted text" }
    val owner = table as TypedDataTuple<*, *>
    require(owner.semanticProperties.none { it.columnName == name && it.profile.id == profile.id }) {
        "Profile ${profile.id} is already declared on ${table.tableName}.$name"
    }
    owner.semanticProperties += SemanticProperty(owner, name, profile)
}

internal class SemanticProperty(val source: TypedDataTuple<*, *>, val columnName: String, val profile: SemanticProfile) {
    val key = vectorDigest(source.tableName.substringAfterLast('.') + "\u0000" + columnName + "\u0000" + profile.fingerprint)
    val store = SemanticStore(this)
    val triggerName = "keep_sem_${key}_sync"

    fun postgresObjects(schema: String, tables: List<Table>): List<PostgresTableObject> {
        require(store in tables) { "Use withAssociatedTables to include semantic search tables for ${source.tableName}" }
        val column = source.columns.single { it.name == columnName }
        require(column.columnType is TextColumnType || column.columnType is VarCharColumnType) { "semanticSearch requires unencrypted text" }
        val context = PostgresRenderContext(schema)
        val target = context.tableName(store)
        val input = "NEW.${context.identifier(columnName)}"
        val id = "NEW.${context.identifier(source.id.name)}"
        val sync = """
            INSERT INTO $target AS current (source_id, source_text, revision, pending)
            VALUES ($id, $input, gen_random_uuid(), NULLIF(btrim($input), '') IS NOT NULL)
            ON CONFLICT (source_id) DO UPDATE SET
                source_text = EXCLUDED.source_text, revision = gen_random_uuid(), embedding = NULL,
                pending = EXCLUDED.pending, indexed_at = NULL,
                lease_token = NULL, lease_until = NULL, attempts = 0, last_error = NULL;
        """.trimIndent()
        return source.postgresObjects {
            rowTrigger(triggerName, "${triggerName}_fn") {
                after(PostgresTriggerEvent.INSERT, PostgresTriggerEvent.UPDATE)
                onInsert { sql("-- KEEP semantic search v1\n$sync") }
                onUpdate {
                    sql("-- KEEP semantic search v1\nIF $input IS DISTINCT FROM OLD.${context.identifier(columnName)} THEN\n$sync\nEND IF;")
                }
            }
        }
    }
}

/** One table per source property and embedding space; revisions prevent stale publication and ID-reuse races. */
internal class SemanticStore(val property: SemanticProperty) : Table(
    property.source.tableName.substringBeforeLast('.', "").let { if (it.isEmpty()) "" else "$it." } + "keep_sem_${property.key}",
), DataTableSchema {
    val sourceId: Column<*> = when (val owner = property.source) {
        is UuidDataTable<*> -> javaUUID("source_id").references(owner.id, onDelete = ReferenceOption.CASCADE)
        is DataTable<*> -> long("source_id").references(owner.id, onDelete = ReferenceOption.CASCADE)
        else -> error("Unsupported semantic source table")
    }
    val revision = javaUUID("revision").defaultExpression(CustomFunction("gen_random_uuid", UUIDColumnType()))
    val sourceText = text("source_text").nullable()
    val embedding = embeddingVector("embedding", property.profile.dimensions).nullable()
    val pending = bool("pending").default(true)
    val indexedAt = long("indexed_at").nullable()
    val leaseToken = javaUUID("lease_token").nullable()
    val leaseUntil = long("lease_until").nullable()
    val attempts = integer("attempts").default(0)
    val lastError = text("last_error").nullable()
    override val primaryKey = PrimaryKey(sourceId)

    override val postgresObjects: List<PostgresTableObject>
        get() = property.profile.index?.let { hnswObjects(embedding, property.profile.metric, it, "keep_vec_${property.key}") }.orEmpty()
}
