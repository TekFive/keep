# Migrations

Applications use this package to apply a sequence of database changes and keep a
record of the versions that have already run.

## Subpackages

| Package | Responsibility |
| --- | --- |
| [dynamic](dynamic/_package.md) | Compare a schema declaration with PostgreSQL and plan the changes. |

## Code

| Type | Responsibility |
| --- | --- |
| `Migration` | Defines a version, a name, and the change to apply. |
| `MigrationRunner` | Selects the database, validates each version list, and applies pending changes in order. |
| `MigrationHistoryTable`, `MigrationHistory` | Map the default history and the separate histories of named modules. |

## Database tables

| Table | Contents |
| --- | --- |
| `keep_schema_migrations` | Applied versions for callers using the default history. |
| `keep_schema_migrations_<namespace>` | Applied versions for one module in the selected schema. |

## Architecture

A database handle selects a database and can select a schema. A namespace gives
a module its own version history in that schema. A transaction-level advisory
lock serializes history creation. A session-level advisory lock serializes
each version until the migration and its history row commit.

The handle overload uses independent transactions. The default overload joins
an active transaction, so applying a migration also commits any pending caller
writes. A migration that issues an early commit must handle a retry if it fails
before recording its version.
