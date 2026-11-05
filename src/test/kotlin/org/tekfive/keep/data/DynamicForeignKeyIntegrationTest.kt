package org.tekfive.keep.data

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tekfive.keep.migration.dynamic.DropFunction
import org.tekfive.keep.migration.dynamic.DropTrigger
import org.tekfive.keep.migration.dynamic.PostgresMigrationGenerator
import org.tekfive.keep.schema.AppSchema
import org.tekfive.keep.schema.PostgresFreshInstallGenerator
import java.sql.SQLException
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private const val DYNAMIC_SCHEMA = "keep_dynamic_fk_test"
private val firstId = UUID.fromString("00000000-0000-0000-0000-000000000001")
private val secondId = UUID.fromString("00000000-0000-0000-0000-000000000002")

private class DynamicFixture(
    action: ReferenceOption = ReferenceOption.CASCADE,
    targetCount: Int = 2,
    declare: Boolean = true,
) : AppSchema(DYNAMIC_SCHEMA) {
    val a = object : UuidDataTable<DynamicTargetData>("$DYNAMIC_SCHEMA.a") {}
    val b = object : UuidDataTable<DynamicTargetData>("$DYNAMIC_SCHEMA.b") {}
    val source = object : UuidDataTable<DynamicSourceData>("$DYNAMIC_SCHEMA.refs") {
        val targetId = column(DynamicSourceData::targetId).indexWithStandardName().apply {
            if (declare) dynamicForeignKey(*listOf(a, b).take(targetCount).toTypedArray(), onDelete = action)
        }.also { if (action == ReferenceOption.SET_DEFAULT) it.default(secondId) }
    }
    override val tables = listOf(source, b, a)
    override val sequences = emptyList<String>()
}

class DynamicForeignKeyIntegrationTest {
    private lateinit var database: Database

    @BeforeTest
    fun setup() { database = TestDatabase.connect() }

    @AfterTest
    fun cleanup() { transaction(database) { exec("DROP SCHEMA IF EXISTS $DYNAMIC_SCHEMA CASCADE") } }

    private fun install(fixture: DynamicFixture) {
        transaction(database) { PostgresFreshInstallGenerator.plan(fixture).statements.forEach { exec(it) } }
    }

    private fun seed() = transaction(database) {
        exec("INSERT INTO $DYNAMIC_SCHEMA.a (id) VALUES ('$firstId')")
        exec("INSERT INTO $DYNAMIC_SCHEMA.b (id) VALUES ('$secondId')")
        exec("INSERT INTO $DYNAMIC_SCHEMA.refs (id, target_id) VALUES ('${UUID.randomUUID()}', '$firstId'), ('${UUID.randomUUID()}', '$secondId'), ('${UUID.randomUUID()}', NULL)")
    }

    private fun values(): List<UUID?> = transaction(database) {
        exec("SELECT target_id FROM $DYNAMIC_SCHEMA.refs") { rows ->
            buildList { while (rows.next()) add(rows.getObject(1, UUID::class.java)) }
        }!!
    }

    @Test
    fun `cascade handles either target bulk SQL and null references`() {
        val fixture = DynamicFixture()
        install(fixture)
        seed()
        transaction(database) {
            val extra = UUID.randomUUID()
            exec("INSERT INTO $DYNAMIC_SCHEMA.a (id) VALUES ('$extra')")
            exec("INSERT INTO $DYNAMIC_SCHEMA.refs (id, target_id) VALUES ('${UUID.randomUUID()}', '$extra'), ('${UUID.randomUUID()}', '$extra')")
        }
        transaction(database) {
            exec("DELETE FROM $DYNAMIC_SCHEMA.a")
            rollback()
        }
        assertEquals(5, values().size)
        transaction(database) { exec("DELETE FROM $DYNAMIC_SCHEMA.a") }
        assertEquals(setOf(secondId, null), values().toSet())
        transaction(database) { exec("DELETE FROM $DYNAMIC_SCHEMA.b") }
        assertEquals(listOf(null), values())
        val plan = PostgresMigrationGenerator.plan(database, fixture, true)
        assertTrue(plan.isEmpty, plan.sqlStatements.joinToString("\n"))
    }

    @Test
    fun `AppSchema installs set null actions on both targets`() {
        val fixture = DynamicFixture(ReferenceOption.SET_NULL)
        transaction(database) {
            exec("CREATE SCHEMA $DYNAMIC_SCHEMA")
            exec("SET LOCAL search_path TO $DYNAMIC_SCHEMA, public")
            fixture.create()
        }
        seed()
        transaction(database) {
            exec("DELETE FROM $DYNAMIC_SCHEMA.a")
            exec("DELETE FROM $DYNAMIC_SCHEMA.b")
        }
        assertEquals(listOf(null, null, null), values())
    }

    @Test
    fun `set default uses database default and preserves unrelated rows`() {
        install(DynamicFixture(ReferenceOption.SET_DEFAULT))
        seed()
        transaction(database) { exec("DELETE FROM $DYNAMIC_SCHEMA.a") }
        assertEquals(2, values().count { it == secondId })
        assertEquals(1, values().count { it == null })
    }

    @Test
    fun `restrict and no action reject referenced deletes and roll back bulk deletion`() {
        for (action in listOf(ReferenceOption.RESTRICT, ReferenceOption.NO_ACTION)) {
            install(DynamicFixture(action))
            seed()
            transaction(database) { exec("INSERT INTO $DYNAMIC_SCHEMA.a (id) VALUES ('${UUID.randomUUID()}')") }
            for (table in listOf("a", "b")) {
                val failure = assertFailsWith<SQLException> {
                    transaction(database) {
                        maxAttempts = 1
                        exec("DELETE FROM $DYNAMIC_SCHEMA.$table")
                    }
                }
                assertEquals("23503", failure.sqlState)
            }
            assertEquals(setOf(firstId, secondId, null), values().toSet())
            transaction(database) {
                assertEquals(2, exec("SELECT count(*) FROM $DYNAMIC_SCHEMA.a") { it.next(); it.getInt(1) })
            }
            transaction(database) {
                exec("DELETE FROM $DYNAMIC_SCHEMA.refs")
                exec("DELETE FROM $DYNAMIC_SCHEMA.a")
                exec("DELETE FROM $DYNAMIC_SCHEMA.b")
            }
            cleanup()
        }
    }

    @Test
    fun `migration installs declarations and replaces actions without changing data`() {
        install(DynamicFixture(declare = false))
        seed()
        val cascade = DynamicFixture()
        PostgresMigrationGenerator.plan(database, cascade, true).execute(database)
        assertEquals(3, values().size)
        val nullable = DynamicFixture(ReferenceOption.SET_NULL)
        PostgresMigrationGenerator.plan(database, nullable, true).execute(database)
        transaction(database) { exec("DELETE FROM $DYNAMIC_SCHEMA.a") }
        assertEquals(3, values().size)
        assertEquals(2, values().count { it == null })
        val plan = PostgresMigrationGenerator.plan(database, nullable, true)
        assertTrue(plan.isEmpty, plan.sqlStatements.joinToString("\n"))
    }

    @Test
    fun `migration removes obsolete target triggers and later cleans orphan functions`() {
        install(DynamicFixture())
        seed()
        val reduced = DynamicFixture(targetCount = 1)
        val plan = PostgresMigrationGenerator.plan(database, reduced, true)
        assertEquals(1, plan.statements.filterIsInstance<DropTrigger>().size)
        assertTrue(plan.statements.none { it is DropFunction })
        plan.execute(database)
        transaction(database) { exec("DELETE FROM $DYNAMIC_SCHEMA.b") }
        assertTrue(secondId in values())
        val cleanup = PostgresMigrationGenerator.plan(database, reduced, false)
        assertEquals(1, cleanup.statements.filterIsInstance<DropFunction>().size)
        cleanup.execute(database)
        assertTrue(PostgresMigrationGenerator.plan(database, reduced, false).isEmpty)
        val removed = DynamicFixture(declare = false)
        PostgresMigrationGenerator.plan(database, removed, false).execute(database)
        transaction(database) { exec("DELETE FROM $DYNAMIC_SCHEMA.a") }
        assertTrue(firstId in values())
        assertTrue(PostgresMigrationGenerator.plan(database, removed, false).isEmpty)
    }

    @Test
    fun `migration adds a target and leaves unrelated triggers intact`() {
        install(DynamicFixture(targetCount = 1))
        seed()
        val customName = "keep_dfk_${"0".repeat(24)}_${"0".repeat(16)}_del"
        transaction(database) {
            exec("CREATE FUNCTION $DYNAMIC_SCHEMA.${customName}_fn() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN OLD; END;'")
            exec("CREATE TRIGGER $customName AFTER DELETE ON $DYNAMIC_SCHEMA.b FOR EACH ROW EXECUTE FUNCTION $DYNAMIC_SCHEMA.${customName}_fn()")
        }
        val fixture = DynamicFixture()
        PostgresMigrationGenerator.plan(database, fixture, false).execute(database)
        transaction(database) { exec("DELETE FROM $DYNAMIC_SCHEMA.b") }
        assertEquals(setOf(firstId, null), values().toSet())
        transaction(database) {
            assertEquals(1, exec("SELECT count(*) FROM pg_trigger WHERE tgname = '$customName'") { it.next(); it.getInt(1) })
        }
    }
}
