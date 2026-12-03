package org.tekfive.keep.audit

import java.util.UUID

/** Correlates synchronous audited writes on the calling thread with an application action. */
object AuditAction {
    private val actionId = ThreadLocal<UUID>()

    internal val currentId: UUID?
        get() = actionId.get()

    fun <T> withId(id: UUID, block: () -> T): T {
        val previous = actionId.get()
        actionId.set(id)
        try {
            return block()
        } finally {
            if (previous == null) {
                actionId.remove()
            } else {
                actionId.set(previous)
            }
        }
    }
}
