package org.tekfive.keep.audit

import org.tekfive.jfk.JsonObject
import java.time.Instant
import java.util.UUID

/** Identifies the write that produced a snapshot. */
enum class AuditOperation {
    CREATE,
    UPDATE,
    REMOVE,
}

/**
 * [data] is the detached, redacted snapshot after a create or update, or immediately before removal.
 * [snapshotId] identifies the history entry in the root table. [actionId] is shared by writes in [AuditAction.withId].
 */
class AuditResourceChange<W : Any> internal constructor(
    val actionId: UUID?,
    val operation: AuditOperation,
    val snapshotId: Long,
    val rootId: UUID,
    val childPropertyId: UUID?,
    val childId: UUID?,
    val writer: W,
    val createdAt: Instant,
    val propertyChanges: List<UUID>,
    val data: JsonObject,
)
