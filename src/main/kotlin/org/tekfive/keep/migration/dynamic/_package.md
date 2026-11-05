# Dynamic migrations

This package works out which database changes an application needs, makes those
changes available for review, and executes a selected plan. It compares the
application's schema declarations with the database's current structure.

## Code

| Type (file) | Responsibility |
| --- | --- |
| `PostgresMigrationGenerator` (`PostgresMigrationGenerator.kt`) | Combines PostgreSQL metadata and Exposed migration output into an ordered plan. |
| `PostgresMigrationPlan` (`PostgresMigrationPlan.kt`) | Holds executable and suppressed changes, renders SQL, and delegates execution. |
| `PostgresMigrationStatement` (`PostgresMigrationStatement.kt`) | Represents a typed operation with SQL rendering and execution requirements. |
| `PostgresMigrationExecutor` (`PostgresMigrationExecutor.kt`) | Executes plans transactionally or through an explicit autocommit path. |
| `QualifiedName`, SQL value types (`PostgresDefinitions.kt`) | Represent database names and SQL fragments used by typed operations. |
| `ExposedStatementAdapter` (`ExposedStatementAdapter.kt`) | Converts supported Exposed SQL into typed migration operations. |
| `DynamicForeignKeyPlanner.kt` | Removes generated dynamic foreign-key triggers and functions that are no longer declared. |
| `SemanticTriggerPlanner.kt` | Removes retired property-search triggers before their supporting tables change. |

## Architecture

### Planning

The generator validates the [schema declarations](../../schema/_package.md), reads
the PostgreSQL catalog, and delegates comparison of indexes, foreign keys,
expression constraints, enums, and views to focused planners. Column rename
metadata lets existing columns retain their data under new names.

Planning can create temporary objects or simulate prerequisite changes inside
savepoints to compare PostgreSQL's own normalized definitions. These changes are
rolled back before the plan is returned. Planning therefore requires DDL
privileges and can acquire locks.

### Index names

Index comparisons use the names PostgreSQL stores: long names are truncated to
63 UTF-8 bytes without splitting a character. This lets the planner recognize
existing indexes created from longer declarations, including generated indexes
on foreign-key columns. The same matching applies when protecting declared
indexes from Exposed-generated drops. Undeclared indexes remain eligible for
removal.

The Exposed SQL adapter also truncates index names in create and drop statements
before constructing typed operations, so missing indexes with long Unicode names
can be restored.

Declared index comparisons include operator classes and PostgreSQL storage
parameters (`reloptions`). Changing either recreates the index. Integer `WITH`
options are represented in typed statements and parsed from Exposed SQL.
Declarations with `concurrently = true` produce concurrent create/drop operations
for replacements and require explicit autocommit execution; temporary indexes
used for canonical comparison remain ordinary transactional operations.

### Execution and suppressed changes

Dynamic foreign keys expand into ordinary trigger declarations, so changes to
delete actions replace their function bodies. Removing a target or declaration
removes the obsolete generated triggers before table and column changes. Cleanup
requires both KEEP's reserved `keep_dfk_` naming pattern and its function-body
marker; unrelated triggers are preserved. Function removal follows the normal
destructive-change rules. Orphaned generated functions retained by a
non-destructive plan remain discoverable for later cleanup.

Semantic search uses the same ownership approach with `keep_sem_` names and a
semantic function marker. Retiring a profile detaches its invalidation trigger
before the old embedding table is considered for removal. Vector extension
prerequisites explicitly install in `public`; missing prerequisites are simulated
before vector type and index comparisons.

With `nonDestructive = true`, operations classified by
`DestructivePostgresMigrationChange` move to `suppressedStatements`. Index drops
are not classified as destructive. A plan is empty only when both its executable
and suppressed lists are empty.

Normal execution joins or opens an Exposed transaction and uses a savepoint to
roll back a failed plan. Operations requiring autocommit use a separate connection;
earlier successful statements remain committed if a later statement fails.
Dynamic execution does not record a version in the migration history table.
