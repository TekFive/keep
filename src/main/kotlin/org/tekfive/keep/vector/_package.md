# Vector search

This package finds records whose text has similar meaning. Applications choose
the model that turns text into numbers; KEEP stores those numbers, refreshes them
when text changes, and searches within the application's normal record filters.

## Code

| Type or API | Responsibility |
| --- | --- |
| `EmbeddingVector`, `VectorColumnType` | Store immutable, finite numeric vectors with explicit dimensions and value equality. |
| `embeddingVector`, property `column` overloads | Declare caller-supplied vector values, including nullable properties. |
| `VectorMetric`, distance expressions | Express cosine, Euclidean, and negative-inner-product distance using bound parameters. |
| `HnswIndexOptions`, `hnswIndex` | Declare an optional approximate index with validated construction settings. |
| `SemanticProfile`, `semanticSearch` | Associate a text property with an embedding space and generated supporting storage. |
| `EmbeddingProvider`, `EmbeddingProviders` | Connect profiles to application-owned document and query inference. |
| `searchSimilar`, `SimilarityMatch`, `VectorSearchOptions` | Search ready embeddings with source query filters and return records with distances. |
| `SemanticIndexer` | Backfill, claim, publish, retry, and inspect durable embedding work. |
| `SemanticIndexJobSpec` | Run a bounded refresh batch through KEEP's existing job system. |

## Database tables

| Table | Description |
| --- | --- |
| `keep_sem_<hash>` | One generated table for each source property and profile space. Stores the native source ID, captured text, revision token, embedding, lease, attempts, error class, and completion time. |

## Architecture

### Declaring searchable properties

Use PostgreSQL 13 or newer with pgvector 0.8.0 or newer available on the server.
Declare `KeepSchema.VECTOR` in the schema's extensions. KEEP installs the extension
in `public` and checks its location and version. Application connections must
include `public` in their search path so vector types, operators, and index
operator classes can be resolved.

```kotlin
val descriptionSearch = SemanticProfile(
    id = "procedure-description-v1",
    model = "application-model",
    modelRevision = "2026-01",
    dimensions = 768,
    index = HnswIndexOptions(), // Omit to start without an approximate index.
)

object Procedures : UuidDataTable<Procedure>("app.procedures") {
    val description = column(Procedure::description).semanticSearch(descriptionSearch)
}

object ProcedureSchema : KeepSchema("app") {
    override val extensions = listOf(VECTOR)
    override val tables = withAssociatedTables(listOf(Procedures))
}
```

Both UUID and Long source IDs are supported. `semanticSearch` preserves the text
column's property mapping and nullable type; the record needs no embedding
constructor property. It supports unencrypted `TEXT` and `VARCHAR`. Encrypted
columns and arbitrary transformed columns are rejected. Each source property can
declare multiple profiles with different IDs for a staged rollout.

The supporting table has a native foreign key with `ON DELETE CASCADE`. It stores
the captured source text together with a random revision token so workers always
embed the text belonging to that revision. Embedding storage is derived data and
does not create audit snapshots for each refresh.

### Provider wiring and background work

Implement `EmbeddingProvider` for the application's model. It must return one
document vector for each supplied input, in order, and provide the corresponding
query embedding mode. KEEP trims input text; any additional preprocessing belongs
to the provider and must be reflected in the profile's `preprocessingVersion`.
The provider's model and revision must match its registered profile.

```kotlin
val providers = EmbeddingProviders().register(descriptionSearch, applicationEmbedder)
val indexer = SemanticIndexer(ProcedureSchema, database, providers)

// For rows that existed before the declaration was installed:
while (indexer.backfill(Procedures.description, batchSize = 1000) > 0) { }

// Schedule this spec repeatedly using the application's job coordinator.
val refreshJob = SemanticIndexJobSpec(indexer, Procedures.description, batchSize = 100)
// A caller can also run one batch directly:
val batch = indexer.processBatch(Procedures.description)
```

Schema installation creates invalidation triggers. Inserting a source row or
changing the declared property captures its text, replaces its revision, clears
its old embedding, and records pending work in the same transaction. Unrelated
updates preserve the embedding. This also covers direct SQL writes; rollbacks
restore both the source and its search state.

Workers claim a bounded batch with row locks and expiring leases, then close the
transaction before invoking the provider. Publication checks both revision and
lease token. Edits, deletions, reused source IDs, and newer claims invalidate an
old result. A slow or crashed worker's lease eventually becomes reclaimable.
Duplicate inference can occur after lease expiry, so providers should tolerate
repeated requests. Provider failures retain pending work with a retry delay and
attempt limit; `retryFailed` releases exhausted records for another attempt cycle.

`SemanticIndexJobSpec` executes one batch per run. Registering and scheduling it
is application-owned. Its job retries complement the per-record retry limit.
`status` reports ready, pending, exhausted, empty, and missing records. Blank and
null properties have no searchable vector; whitespace-only inputs missed by the
database's simple blank check are cleared by the worker.

### Searching and scope

```kotlin
val matches = Procedures.searchSimilar(
    property = Procedures.description,
    query = "recover access to an account",
    providers = providers,
    database = database,
    limit = 20,
)
```

The text overload requires no active database transaction: it generates a query
vector first and then opens the search transaction. The vector overload accepts
a precomputed `EmbeddingVector` and works inside an existing transaction. Supplied
query vectors must belong to the selected profile's embedding space. Select the
profile explicitly when a property has more than one declaration.

Search preserves `TypedDataTuple.createQuery()` joins, filters, selected fields,
and distinct behavior, and applies any additional caller filter before limiting
results. It replaces the source ordering with distance ordering. The source query
must return one row per record and must be unpaged, without grouping or
`DISTINCT ON`. Results are mapped through the table without using the ID cache as
a substitute for scoped retrieval. Stale, pending, and blank embeddings are
excluded. A distance is a metric value, not a confidence percentage; smaller
values are closer, including negative inner-product distances.

Exact search is the default. Its ordering expression deliberately bypasses the
approximate distance index even when one exists. Approximate mode uses the direct
distance operator, enables strict iterative HNSW scanning, and restores its
transaction-local tuning settings after the query. It can return fewer results
than requested and does not guarantee complete recall. Limits are bounded to
1..10000; pagination and total match counts are not part of this API.

### Numeric vector properties and indexes

Import the property `column` overloads from this package for `EmbeddingVector`
properties, or call `embeddingVector(name, dimensions)` directly. The distinct
helper name avoids Exposed's built-in mutable-array `vector` member. Components
are finite 32-bit floats, and dimensions must match. Cosine query and generated
document vectors must be nonzero. Nullable distance expressions preserve SQL NULL.

`column.hnswIndex(metric, options)` attaches an index to a KEEP table. Standalone
Exposed tables can declare a PostgreSQL index using `indexKey(operatorClass =
"vector_cosine_ops")`. HNSW indexes on `vector` support at most 2000 dimensions;
exact storage and search support up to 16000. Indexes and queries must use the
same metric. Low-level distance expressions compose with ordinary Exposed SQL.

### Profiles and migrations

The storage identity includes the source table, SQL column, profile ID, model,
model revision, preprocessing version, dimensions, and metric. Changing any of
these creates a distinct embedding space. Keep old and new profiles declared
during backfill, switch queries explicitly, then remove the old declaration.
Index tuning preserves storage identity and migrates the index independently.

Use KEEP's schema installation or migration APIs to install supporting tables,
triggers, and indexes. Exposed's `SchemaUtils` alone does not install the semantic
triggers. Migration removes obsolete generated triggers before supporting-table
changes. Non-destructive mode can retain old tables and functions; review the
suppressed changes when retiring a profile.

Concurrent HNSW index builds use `HnswIndexOptions(concurrently = true)` and require
the migration plan's explicit autocommit executor. Fresh installations create
indexes transactionally. Existing rows become searchable after bounded backfill
and worker processing; deploying a declaration does not call an inference service.

## FAQs

**Does this replace `TsVector` full-text search?**
No. `TsVector` supports keyword matching and ranking. This package adds numeric
similarity and single-property semantic search. Combined-property embeddings,
document chunks, and hybrid rank fusion are outside this API.

**Does KEEP choose an embedding service?**
The application supplies the provider, credentials, and model. The database
extension is required; this package adds no provider SDK dependency.
