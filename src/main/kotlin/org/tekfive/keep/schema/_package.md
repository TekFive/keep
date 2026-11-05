# Schema definitions

This package describes the database an application needs. The same declarations
support installing a new database and comparing an existing database with the
application's expected structure.

## Code

| Type (file) | Responsibility |
| --- | --- |
| `KeepSchema` (`KeepSchema.kt`) | Groups tables, views, types, sequences, extensions, and SQL hooks under one schema name. |
| `AppSchema` (`AppSchema.kt`) | Provides transaction-based creation and removal of application tables and their supporting objects. |
| `PostgresFreshInstallGenerator`, `PostgresFreshInstallPlan` | Render and write installation SQL without connecting to a database. |
| `PostgresTableObject`, `PostgresTableObjectsBuilder` (`PostgresTableObjects.kt`) | Declare PostgreSQL constraints, indexes, and row triggers attached to a table. |
| `PostgresIndexDefinition`, `PostgresIndexKey` (`PostgresIndexDefinition.kt`) | Describe index columns or expressions, operator classes, ordering, tuning options, included columns, and predicates. |
| `PostgresViewDefinition` (`PostgresViewDefinition.kt`) | Defines ordinary or materialized views using SQL or Exposed queries and records their dependencies. |
| `PostgresRenderContext` (`PostgresTableObjects.kt`), `PostgresTargetVersion` | Supply the schema and PostgreSQL version used when rendering SQL. |

## Architecture

### Shared declarations

`KeepSchema.declaredPostgresObjects` combines schema declarations with objects
owned by tables and columns. View declarations are validated and ordered by their
references. Tables and views used by those references must belong to the schema.

Column-declared dynamic foreign keys expand into row triggers on every declared
target table. Expansion resolves the source column's final nullability and
requires every target to belong to the schema. The resulting triggers use the
same installation and migration machinery as explicit row-trigger declarations.

Semantic property declarations expand into source-row invalidation triggers;
`withAssociatedTables` includes their generated embedding storage. Schemas using
KEEP vector columns declare `KeepSchema.VECTOR`. Installation enables pgvector
in `public` and checks PostgreSQL 13+ and pgvector 0.8.0+ before creating vector
objects. Live migration planning validates the installed extension after
simulating any missing extension prerequisite.

Fresh installation renders types and sequences before tables, then supporting
objects and views. The offline rendering context supplies PostgreSQL dialect
information to Exposed without executing SQL. Comparing an installed schema is
handled by [dynamic migrations](../migration/dynamic/_package.md).

### Name validation

Index keys can declare an unqualified operator class through
`column.indexKey(operatorClass = "vector_cosine_ops")`. Operator classes are
quoted separately from the column or expression. `storageParameters` accepts
positive integer options such as HNSW `m` and `ef_construction`; parameter names
must be lowercase identifiers. Database-specific ranges remain enforced by
PostgreSQL. An index declared with `concurrently = true` uses concurrent creation
and replacement during migrations. Fresh installation uses ordinary creation so
the installation can remain transactional.

Indexes share a name space with tables, views, and sequences. Shared validation
compares their stored names, including PostgreSQL's 63-byte truncation of long
index names at UTF-8 character boundaries. It rejects index names that collide
after truncation, even when their original declarations differ.

Explicit PostgreSQL object declarations also enforce their own name and structure
requirements before SQL is rendered.
