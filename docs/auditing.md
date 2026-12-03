# Auditing record changes

[Usage guide index](README.md) · [KEEP README](../README.md)

[![PostgreSQL logo](https://www.postgresql.org/media/img/about/press/elephant.png)](https://www.postgresql.org/)

[![Tink logo](https://github.com/tink-crypto.png?size=64)](https://developers.google.com/tink)

`AuditedUuidTable<Record, Writer>` adds writer-required saves, property provenance,
and encrypted historical snapshots to `UuidDataTable`. Applications provide a writer
codec and bind their creation-writer and provenance properties through
`AuditStateBinding`. Mutable properties declare stable IDs with `.audited(id)`;
encrypted secrets use `.secret(id)` and stay out of snapshots.

Updates lock the stored row and preserve other writers' changes to untouched fields.
The row write and snapshot share a savepoint, including when an application catches
a failed operation. Parent/child history and independently audited values inside a
JSON column use explicit declarations and contributors. Applications retain their
authorization, archiving, writer-priority, and other business rules.

Use `withAssociatedTables` when assembling schema tables to include each root's
snapshot table. See the [audit package guide](../src/main/kotlin/org/tekfive/keep/audit/_package.md)
for declaration, serialization, transaction, and history contracts.

## Using an audited table

1. Define a record extending `UuidData`, with creation-writer and property-provenance fields.
2. Supply an `AuditWriterCodec` for your application's user or system identity.
3. Extend `AuditedUuidTable<Record, Writer>` and bind the attribution properties with `AuditStateBinding`.
4. Mark each mutable property as audited, secret, or unaudited; initialize encryption before constructing encrypted columns.
5. Add the root table and its supporting snapshot table through `withAssociatedTables` in your schema.
6. Use writer-aware operations for every change:

```kotlin
// accounts is your configured AuditedUuidTable; writer is your application identity.
db {
    accounts.save(account, writer)
    accounts.edit(account.id, writer) { current ->
        current.displayName = "Updated name"
    }
    accounts.remove(account, writer)
}
```

The calls above illustrate the API; define `accounts`, `account`, and `writer` in
application code. Ordinary inherited writes without a writer are rejected. Direct
SQL and database cascades do not create audit snapshots.

Read the [audit package guide](../src/main/kotlin/org/tekfive/keep/audit/_package.md)
for codec declarations, property IDs, transaction behavior, children, and history queries.

## Delivering changes to another audit store

Override `onAuditChange` on the root table and insert an outbox entry using the
current transaction. KEEP calls the hook for changes to the root and its children.
The event includes the writer, operation, changed property IDs, resource identities,
snapshot ID, and the redacted snapshot data. For an update, read the previous
values with `snapshotTable.previousSnapshot(change)?.data`. Supply a shared action ID at the call
site when the audit record belongs to a request or job.

```kotlin
AuditAction.withId(requestId) {
    accounts.edit(account.id, writer) { it.displayName = "Updated name" }
}
```

A separate worker can deliver committed outbox entries to the destination.
The application owns the outbox table and its delivery policy.

## Next steps

Start with [UUID tables](tables.md), then configure [encrypted storage](encryption.md).
