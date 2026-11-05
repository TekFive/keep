package org.tekfive.keep.migration.dynamic

import org.tekfive.keep.schema.KeepSchema
import org.tekfive.keep.schema.PostgresRowTriggerDefinition
import java.sql.Connection

/** Removes only objects carrying both KEEP's generated names and its function-body ownership marker. */
internal fun planRemovedDynamicForeignKeyTriggers(
    connection: Connection,
    keepSchema: KeepSchema,
): List<PostgresMigrationStatement> {
    val desired = keepSchema.declaredPostgresObjects.filterIsInstance<PostgresRowTriggerDefinition>()
    val desiredTriggers = desired.mapTo(mutableSetOf()) {
        it.table.tableName.substringAfterLast('.').removeSurrounding("\"") to it.name
    }
    val desiredFunctions = desired.mapTo(mutableSetOf()) { it.functionName }
    val generatedName = Regex("keep_dfk_[0-9a-f]{24}(?:_[0-9a-f]{16}_del|_check)")
    val functions = linkedMapOf<String, MutableList<DynamicForeignKeyTriggerUse>>()

    connection.prepareStatement(
        """
        SELECT function.proname, function.prosrc,
               trigger.tgname, relation.relname, relation_namespace.nspname
        FROM pg_proc function
        JOIN pg_namespace function_namespace ON function_namespace.oid = function.pronamespace
        JOIN pg_language language ON language.oid = function.prolang
        LEFT JOIN pg_trigger trigger ON trigger.tgfoid = function.oid
        LEFT JOIN pg_class relation ON relation.oid = trigger.tgrelid
        LEFT JOIN pg_namespace relation_namespace ON relation_namespace.oid = relation.relnamespace
        WHERE function_namespace.nspname = ?
          AND function.pronargs = 0
          AND function.prorettype = 'pg_catalog.trigger'::regtype
          AND language.lanname = 'plpgsql'
        ORDER BY function.proname, relation_namespace.nspname, relation.relname, trigger.tgname
        """.trimIndent()
    ).use { statement ->
        statement.setString(1, keepSchema.schemaName)
        statement.executeQuery().use { rows ->
            while (rows.next()) {
                val functionName = rows.getString(1)
                if (!functionName.endsWith("_fn") || !generatedName.matches(functionName.removeSuffix("_fn"))) continue
                if (rows.getString(2).lineSequence().none { it.trim() == "-- KEEP dynamic foreign key v1" }) continue
                val uses = functions.getOrPut(functionName) { mutableListOf() }
                val triggerName = rows.getString(3) ?: continue
                uses += DynamicForeignKeyTriggerUse(rows.getString(5), rows.getString(4), triggerName)
            }
        }
    }

    val triggersToDrop = mutableListOf<PostgresMigrationStatement>()
    val functionsToDrop = mutableListOf<PostgresMigrationStatement>()
    for ((functionName, uses) in functions) {
        val obsoleteUses = uses.filter { use ->
            use.schema == keepSchema.schemaName &&
                use.trigger == functionName.removeSuffix("_fn") &&
                (use.table to use.trigger) !in desiredTriggers
        }
        obsoleteUses.forEach { use ->
            triggersToDrop += DropTrigger(QualifiedName(use.table, use.schema), use.trigger)
        }
        // Keep functions used by custom triggers or declarations elsewhere. Retained orphan
        // functions are discovered again after a non-destructive plan suppresses their removal.
        if (functionName !in desiredFunctions && obsoleteUses.size == uses.size) {
            functionsToDrop += DropFunction(QualifiedName(functionName, keepSchema.schemaName))
        }
    }
    return triggersToDrop + functionsToDrop
}

private data class DynamicForeignKeyTriggerUse(val schema: String, val table: String, val trigger: String)
