package org.tekfive.keep.migration

import org.jetbrains.exposed.v1.core.Table

/** Table layout used by the default migration history and each module's history. */
open class MigrationHistory internal constructor(name: String) : Table(name) {
    val version = long("version")

    val name = text("name")

    /** Epoch milliseconds when this migration was applied. */
    val appliedAt = long("applied_at")

    val appliedBy = text("applied_by")

    override val primaryKey = PrimaryKey(version)
}

/** The original migration history for an installation. */
object MigrationHistoryTable : MigrationHistory("keep_schema_migrations") {
    private val validNamespace = Regex("[a-z][a-z0-9_]*")

    /** Use this same declaration in a shared schema inventory to preserve a module's history table. */
    fun forNamespace(namespace: String): MigrationHistory {
        val historyName = "${tableName}_$namespace"
        require(validNamespace.matches(namespace) && historyName.length <= 63) {
            "Migration namespace must be a lowercase SQL identifier and fit within a 63-byte history table name."
        }
        return MigrationHistory(historyName)
    }
}
