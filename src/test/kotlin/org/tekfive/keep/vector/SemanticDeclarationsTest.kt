package org.tekfive.keep.vector

import com.google.crypto.tink.Aead
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.UuidDataTable
import org.tekfive.keep.data.column
import org.tekfive.keep.data.dataProperty
import org.tekfive.keep.data.withAssociatedTables
import org.tekfive.keep.encryption.EncryptedTextColumnType
import org.tekfive.keep.schema.KeepSchema
import org.tekfive.keep.schema.PostgresFreshInstallGenerator
import org.tekfive.keep.schema.PostgresRowTriggerDefinition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SemanticDeclarationRecord(var body: String?, var other: String?) : UuidData()

class SemanticDeclarationsTest {
    private fun table(name: String = "documents") = object : UuidDataTable<SemanticDeclarationRecord>(name) {}
    private val profile = SemanticProfile("descriptions-v1", 3, model = "test-model", modelRevision = "2026-01")

    @Test
    fun `profile fingerprint identifies embedding space while index tuning preserves it`() {
        for (changed in listOf(profile.copy(id = "v2"), profile.copy(dimensions = 4),
            profile.copy(metric = VectorMetric.L2), profile.copy(model = "other-model"),
            profile.copy(modelRevision = "2026-02"), profile.copy(preprocessingVersion = "2"))) {
            assertNotEquals(profile.fingerprint, changed.fingerprint)
        }
        assertEquals(profile.fingerprint, profile.copy(index = HnswIndexOptions()).fingerprint)
        assertEquals(profile.fingerprint, profile.copy().fingerprint)
        assertFailsWith<IllegalArgumentException> { profile.validate(EmbeddingVector.of(1f, 2f)) }
        assertFailsWith<IllegalArgumentException> { profile.validate(EmbeddingVector.of(0f, 0f, 0f)) }
        profile.copy(metric = VectorMetric.L2).validate(EmbeddingVector.of(0f, 0f, 0f))
    }

    @Test
    fun `profile declarations reject blank identifiers invalid dimensions and excessive index dimensions`() {
        for (value in listOf("", " ", "bad\u0000value")) {
            assertFailsWith<IllegalArgumentException> { profile.copy(id = value) }
            assertFailsWith<IllegalArgumentException> { profile.copy(model = value) }
            assertFailsWith<IllegalArgumentException> { profile.copy(modelRevision = value) }
            assertFailsWith<IllegalArgumentException> { profile.copy(preprocessingVersion = value) }
        }
        for (dimensions in listOf(-1, 0, 16001)) {
            assertFailsWith<IllegalArgumentException> { profile.copy(dimensions = dimensions) }
        }
        assertFailsWith<IllegalArgumentException> { profile.copy(dimensions = 2001, index = HnswIndexOptions()) }
        profile.copy(dimensions = 2001)
        assertFailsWith<IllegalArgumentException> { VectorSearchOptions(efSearch = 0) }
        assertFailsWith<IllegalArgumentException> { VectorSearchOptions(efSearch = 1001) }
        assertFailsWith<IllegalArgumentException> { VectorSearchOptions(maxScanTuples = 0) }
    }

    @Test
    fun `provider registration requires matching model and revision and rejects duplicates`() {
        fun provider(model: String = profile.model, revision: String = profile.modelRevision) = object : EmbeddingProvider {
            override val model = model
            override val modelRevision = revision
            override fun embedDocuments(texts: List<String>) = texts.map { EmbeddingVector.of(1f, 0f, 0f) }
            override fun embedQuery(text: String) = EmbeddingVector.of(0f, 1f, 0f)
        }
        val providers = EmbeddingProviders()
        assertFailsWith<IllegalArgumentException> { providers.register(profile, provider(model = "wrong")) }
        assertFailsWith<IllegalArgumentException> { providers.register(profile, provider(revision = "wrong")) }
        assertFailsWith<IllegalStateException> { providers.get(profile) }
        val implementation = provider()
        assertSame(providers, providers.register(profile, implementation))
        assertSame(implementation, providers.get(profile.copy(index = HnswIndexOptions())))
        assertFailsWith<IllegalStateException> { providers.register(profile, implementation) }
        assertFailsWith<IllegalStateException> { providers.get(profile.copy(preprocessingVersion = "2")) }
    }

    @Test
    fun `property declaration preserves column metadata and expands supporting tables once`() {
        val source = table()
        val column = source.column(SemanticDeclarationRecord::body)
        assertSame(column, column.semanticSearch(profile))
        assertEquals(SemanticDeclarationRecord::body, column.dataProperty)
        assertTrue(column.columnType.nullable)
        val binding = source.semanticProperties.single()
        assertSame(binding, source.semanticProperty(column, null))
        assertSame(binding, source.semanticProperty(column, profile.copy(index = HnswIndexOptions())))
        val expanded = withAssociatedTables(listOf(source, source))
        assertEquals(listOf(source, binding.store), expanded)
        assertEquals(source.id, binding.store.sourceId.foreignKey!!.references.values.single())
        assertEquals("CASCADE", binding.store.sourceId.foreignKey!!.deleteRule.toString())
        val schema = object : KeepSchema("app") {
            override val tables = expanded
            override val extensions = listOf("vector")
        }
        val definitions = schema.declaredPostgresObjects.filterIsInstance<PostgresRowTriggerDefinition>()
        assertEquals(1, definitions.size)
        assertSame(source, definitions.single().table)
        val ddl = PostgresFreshInstallGenerator.plan(schema).statements.joinToString("\n")
        assertTrue(ddl.contains("IS DISTINCT FROM OLD.\"body\""), ddl)
        assertTrue(ddl.contains("embedding = NULL"), ddl)
    }

    @Test
    fun `multiple profiles need explicit selection and duplicate IDs are rejected`() {
        val source = table()
        val column = source.text("body").semanticSearch(profile)
        assertFailsWith<IllegalArgumentException> { column.semanticSearch(profile) }
        assertFailsWith<IllegalArgumentException> { column.semanticSearch(profile.copy(modelRevision = "2")) }
        val second = profile.copy(id = "descriptions-v2", modelRevision = "2")
        column.semanticSearch(second)
        assertEquals(3, withAssociatedTables(listOf(source)).size)
        assertFailsWith<IllegalArgumentException> { source.semanticProperty(column, null) }
        assertEquals(second, source.semanticProperty(column, second).profile)
        val unrelated = table("unrelated").text("body")
        assertFailsWith<IllegalArgumentException> { source.semanticProperty(unrelated, profile) }
        assertFailsWith<IllegalArgumentException> { source.semanticProperty(source.text("other"), profile) }
    }

    @Test
    fun `requires writable KEEP text and associated storage in the schema`() {
        val plain = object : Table("plain") {}
        assertFailsWith<IllegalArgumentException> { plain.text("body").semanticSearch(profile) }
        val source = table()
        val aead = object : Aead {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray = error("Not used")
            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray = error("Not used")
        }
        val encrypted = source.registerColumn<String>("encrypted", EncryptedTextColumnType("test", aead))
        assertFailsWith<IllegalArgumentException> { encrypted.semanticSearch(profile) }
        @Suppress("UNCHECKED_CAST")
        val invalid = source.integer("number") as Column<String>
        assertFailsWith<IllegalArgumentException> { invalid.semanticSearch(profile) }
        assertTrue(source.semanticProperties.isEmpty())
        with(source) { text("body").semanticSearch(profile).nullable() }
        val missingStorage = object : KeepSchema("app") {
            override val tables = listOf(source)
            override val extensions = listOf("vector")
        }
        assertFailsWith<IllegalArgumentException> { missingStorage.declaredPostgresObjects }
        val missingExtension = object : KeepSchema("app") {
            override val tables = withAssociatedTables(listOf(source))
        }
        assertFailsWith<IllegalArgumentException> { PostgresFreshInstallGenerator.plan(missingExtension) }
    }
}
