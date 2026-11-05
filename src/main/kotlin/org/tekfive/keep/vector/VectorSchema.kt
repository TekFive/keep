package org.tekfive.keep.vector

import org.tekfive.keep.schema.KeepSchema
import java.sql.Connection

internal val KeepSchema.hasVectorColumns: Boolean
    get() = tables.any { table -> table.columns.any { it.columnType is VectorColumnType } }

internal fun KeepSchema.validateVectorDeclarations() {
    if (!hasVectorColumns) return
    require(KeepSchema.VECTOR in extensions) { "Declare KeepSchema.VECTOR in extensions when using vector columns" }
}

/** Used by installation SQL as well as live schema validation, before vector objects are created. */
internal const val VECTOR_REQUIREMENTS_SQL = """DO ${'$'}keep_vector${'$'}
BEGIN
    IF current_setting('server_version_num')::integer < 130000 THEN
        RAISE EXCEPTION 'KEEP vector search requires PostgreSQL 13 or newer';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_extension e JOIN pg_namespace n ON n.oid = e.extnamespace
        WHERE extname = 'vector' AND n.nspname = 'public'
        AND (split_part(extversion, '.', 1)::integer > 0 OR split_part(extversion, '.', 2)::integer >= 8)) THEN
        RAISE EXCEPTION 'KEEP vector search requires pgvector 0.8.0 or newer installed in public';
    END IF;
END;
${'$'}keep_vector${'$'}"""

internal fun requireVectorDatabase(connection: Connection) {
    connection.createStatement().use { it.execute(VECTOR_REQUIREMENTS_SQL) }
}
