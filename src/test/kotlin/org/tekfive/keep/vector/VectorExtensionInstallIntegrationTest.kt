package org.tekfive.keep.vector

import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tekfive.keep.migration.dynamic.CreateExtension
import org.tekfive.keep.migration.dynamic.PostgresMigrationGenerator
import org.tekfive.keep.schema.AppSchema
import org.tekfive.keep.schema.KeepSchema
import org.tekfive.keep.schema.PostgresFreshInstallGenerator
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val EXTENSION_APP_SCHEMA = "vector_app"

private class ExtensionVectorTable : Table("$EXTENSION_APP_SCHEMA.items") {
    val id = integer("id")
    val embedding = embeddingVector("embedding", 3)
    override val primaryKey = PrimaryKey(id)
}

private class ExtensionVectorSchema : AppSchema(EXTENSION_APP_SCHEMA) {
    val items = ExtensionVectorTable()
    override val tables = listOf(items)
    override val extensions = listOf(KeepSchema.VECTOR)
    override val sequences = emptyList<String>()
    override val postgresObjects = hnswObjects(items.embedding, VectorMetric.COSINE, HnswIndexOptions(), "items_vector_hnsw")
}

/** Every case owns an isolated database; the shared container database and its extension are untouched. */
class VectorExtensionInstallIntegrationTest {
    private lateinit var adminUrl: String
    private lateinit var databaseName: String
    private lateinit var database: Database

    @BeforeTest
    fun setup() {
        adminUrl = VectorTestDatabase.connect().url
        databaseName = "keep_vector_extension_" + UUID.randomUUID().toString().replace("-", "")
        DriverManager.getConnection(adminUrl, "test", "test").use { connection ->
            connection.autoCommit = true
            connection.createStatement().use { it.execute("CREATE DATABASE $databaseName") }
        }
        val databaseUrl = adminUrl.substringBefore('?').substringBeforeLast('/') + "/$databaseName"
        database = Database.connect(databaseUrl, driver = "org.postgresql.Driver", user = "test", password = "test")
        transaction(database) {
            assertEquals(0, exec("SELECT count(*) FROM pg_extension WHERE extname = 'vector'") { it.next(); it.getInt(1) })
        }
    }

    @AfterTest
    fun cleanup() {
        if (!::adminUrl.isInitialized || !::databaseName.isInitialized) return
        DriverManager.getConnection(adminUrl, "test", "test").use { connection ->
            connection.autoCommit = true
            connection.createStatement().use { it.execute("DROP DATABASE IF EXISTS $databaseName WITH (FORCE)") }
        }
    }

    private fun verifyDefaultSearchPathQueries(schema: ExtensionVectorSchema) {
        transaction(database) {
            val path = exec("SHOW search_path") { it.next(); it.getString(1) }!!
            assertTrue(EXTENSION_APP_SCHEMA !in path, path)
            assertEquals("public", exec("""
                SELECT n.nspname FROM pg_extension e JOIN pg_namespace n ON n.oid = e.extnamespace WHERE e.extname = 'vector'
            """.trimIndent()) { it.next(); it.getString(1) })
            schema.items.insert {
                it[id] = 1
                it[embedding] = EmbeddingVector.of(1f, 0f, 0f)
            }
            schema.items.insert {
                it[id] = 2
                it[embedding] = EmbeddingVector.of(0f, 1f, 0f)
            }
            val distance = schema.items.embedding.cosineDistance(EmbeddingVector.of(1f, 0f, 0f))
            val nearest = schema.items.select(schema.items.id, distance).orderBy(distance, SortOrder.ASC).limit(1).single()
            assertEquals(1, nearest[schema.items.id])
            assertEquals(0.0, nearest[distance]!!, 1e-6)
        }
        val stable = PostgresMigrationGenerator.plan(database, schema, true)
        assertTrue(stable.isEmpty, stable.sqlStatements.joinToString("\n"))
    }

    @Test
    fun `fresh installation installs absent vector extension in public`() {
        val schema = ExtensionVectorSchema()
        transaction(database) { PostgresFreshInstallGenerator.plan(schema).statements.forEach { exec(it) } }
        verifyDefaultSearchPathQueries(schema)
    }

    @Test
    fun `migration installs absent vector extension in public without committing during planning`() {
        val schema = ExtensionVectorSchema()
        val plan = PostgresMigrationGenerator.plan(database, schema, true)
        assertEquals("public", plan.statements.filterIsInstance<CreateExtension>().single().schema)
        transaction(database) {
            assertEquals(0, exec("SELECT count(*) FROM pg_extension WHERE extname = 'vector'") { it.next(); it.getInt(1) })
        }
        plan.execute(database)
        verifyDefaultSearchPathQueries(schema)
    }

    @Test
    fun `AppSchema installs absent vector extension in public despite local application search path`() {
        val schema = ExtensionVectorSchema()
        transaction(database) {
            exec("CREATE SCHEMA $EXTENSION_APP_SCHEMA")
            exec("SET LOCAL search_path TO $EXTENSION_APP_SCHEMA, public")
            schema.create()
        }
        verifyDefaultSearchPathQueries(schema)
    }
}
