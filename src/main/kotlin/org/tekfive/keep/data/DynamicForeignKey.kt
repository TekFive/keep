package org.tekfive.keep.data

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.java.UUIDColumnType
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.tekfive.keep.schema.PostgresRenderContext
import org.tekfive.keep.schema.PostgresTableObject
import org.tekfive.keep.schema.PostgresTriggerEvent
import org.tekfive.keep.schema.postgresObjects
import java.security.MessageDigest
import java.util.UUID
import kotlin.jvm.JvmName
import kotlin.reflect.KProperty1

/**
 * Declares a UUID reference to any of [targets], with database-trigger delete actions.
 * Targets must use globally unique, stable IDs and belong to the same KeepSchema.
 * Use KEEP schema installation/migration; Exposed SchemaUtils alone does not install triggers.
 * Nullability and property mappings are preserved, including subsequent nullable() chaining.
 * This enforces delete actions only, not target existence on insert/update or target ID changes.
 */
fun <T : UUID?> Column<T>.dynamicForeignKey(
    vararg targets: UuidDataTable<*>,
    onDelete: ReferenceOption = ReferenceOption.CASCADE,
): Column<T> = apply {
    require(table is DataTable<*> || table is UuidDataTable<*>) {
        "dynamicForeignKey requires a KEEP DataTable or UuidDataTable"
    }
    require(columnType is UUIDColumnType) { "A dynamic foreign key requires a UUID column" }
    require(targets.isNotEmpty()) { "A dynamic foreign key requires at least one target table" }
    require(targets.toSet().size == targets.size) { "A dynamic foreign key contains duplicate targets" }
    require(table.foreignKeys.none { key -> key.from.any { it.name == name } }) {
        "A dynamic foreign key cannot also have an ordinary foreign key"
    }
    val owner = table as TypedDataTuple<*, *>
    require(owner.dynamicForeignKeys.none { it.columnName == name }) {
        "A dynamic foreign key is already declared on ${table.tableName}.$name"
    }
    owner.dynamicForeignKeys += DynamicForeignKey(owner, name, targets.toList(), onDelete)
}

/** Creates an indexed UUID dynamic foreign key. */
fun Table.dynamicForeignKey(
    name: String,
    vararg targets: UuidDataTable<*>,
    onDelete: ReferenceOption = ReferenceOption.CASCADE,
): Column<UUID> = javaUUID(name).dynamicForeignKey(*targets, onDelete = onDelete).indexWithStandardName()

/** Creates an indexed dynamic foreign key bound to a record property. */
@JvmName("dynamicForeignKeyUuidProperty")
fun <D> Table.dynamicForeignKey(
    property: KProperty1<D, UUID>,
    vararg targets: UuidDataTable<*>,
    onDelete: ReferenceOption = ReferenceOption.CASCADE,
    name: String = property.standardColumnName(),
): Column<UUID> = dynamicForeignKey(name, *targets, onDelete = onDelete).withDataProperty(property)

/** Nullable property counterpart, including support for SET_NULL delete actions. */
@JvmName("dynamicForeignKeyNullableUuidProperty")
fun <D> Table.dynamicForeignKey(
    property: KProperty1<D, UUID?>,
    vararg targets: UuidDataTable<*>,
    onDelete: ReferenceOption = ReferenceOption.CASCADE,
    name: String = property.standardColumnName(),
): Column<UUID?> = dynamicForeignKey(name, *targets, onDelete = onDelete).nullable().withDataProperty(property)

/** Retains names so nullable/default column replacements are resolved after table initialization. */
internal class DynamicForeignKey(
    private val source: TypedDataTuple<*, *>,
    val columnName: String,
    private val targets: List<UuidDataTable<*>>,
    private val onDelete: ReferenceOption,
) {
    fun postgresObjects(schemaName: String, tables: List<Table>): List<PostgresTableObject> {
        require(targets.all { it in tables }) { "Dynamic foreign-key targets must be declared in KeepSchema.tables" }
        require((targets + source).all {
            val declaredSchema = it.tableName.substringBeforeLast('.', "").removeSurrounding("\"")
            declaredSchema.isEmpty() || declaredSchema == schemaName
        }) { "Dynamic foreign-key source and targets must belong to schema $schemaName" }
        val column = source.columns.single { it.name == columnName }
        require(source.foreignKeys.none { key -> key.from.any { it.name == columnName } }) {
            "A dynamic foreign key cannot also have an ordinary foreign key"
        }
        require(onDelete != ReferenceOption.SET_NULL || column.columnType.nullable) {
            "SET_NULL requires a nullable dynamic foreign-key column: ${source.tableName}.$columnName"
        }
        val context = PostgresRenderContext(schemaName)
        val sourceTable = context.tableName(source)
        val sourceColumn = context.identifier(columnName)
        val prefix = "keep_dfk_${digest(source.tableName.substringAfterLast('.') + "\u0000" + columnName, 24)}"
        return targets.flatMap { target ->
            val triggerName = "${prefix}_${digest(target.tableName.substringAfterLast('.'), 16)}_del"
            val oldId = "OLD.${context.identifier(target.id.name)}"
            val matches = "$sourceColumn = $oldId"
            val action = when (onDelete) {
                ReferenceOption.CASCADE -> "DELETE FROM $sourceTable WHERE $matches;"
                ReferenceOption.SET_NULL -> "UPDATE $sourceTable SET $sourceColumn = NULL WHERE $matches;"
                ReferenceOption.SET_DEFAULT -> "UPDATE $sourceTable SET $sourceColumn = DEFAULT WHERE $matches;"
                ReferenceOption.RESTRICT, ReferenceOption.NO_ACTION -> """
                    IF EXISTS (SELECT 1 FROM $sourceTable WHERE $matches) THEN
                        RAISE EXCEPTION USING ERRCODE = '23503', MESSAGE = 'Delete violates dynamic foreign key';
                    END IF;
                """.trimIndent()
            }
            target.postgresObjects {
                rowTrigger(triggerName, "${triggerName}_fn") {
                    after(PostgresTriggerEvent.DELETE)
                    onDelete {
                        sql("-- KEEP dynamic foreign key v1\n$action")
                    }
                }
            }
        }
    }
}

private fun digest(value: String, length: Int): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8))
    .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    .take(length)
