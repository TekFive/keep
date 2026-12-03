package org.tekfive.keep.audit

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.tekfive.keep.data.TestDatabase
import org.tekfive.keep.encryption.DatabaseEncryptionProvider
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class AuditResourceChangeTest {
    private object Outbox : Table("audit_change_test_outbox") {
        val snapshotId = long("snapshot_id")
        override val primaryKey = PrimaryKey(snapshotId)
    }

    private lateinit var db: Database
    private lateinit var roots: AuditRows
    private lateinit var children: ChildRows
    private var consume: (AuditResourceChange<TestWriter>) -> Unit = {}

    @BeforeEach
    fun setup(@TempDir directory: Path) {
        initializeAuditTestEncryption(directory)
        db = TestDatabase.connect()
        roots = object : AuditRows("audit_change_test_roots") {
            override fun onAuditChange(change: AuditResourceChange<TestWriter>) {
                Outbox.insert { it[snapshotId] = change.snapshotId }
                consume(change)
            }
        }
        children = ChildRows("audit_change_test_children", roots.childRows)
        transaction(db) {
            exec("CREATE SEQUENCE IF NOT EXISTS globalid")
            SchemaUtils.create(roots, roots.snapshotTable, children, Outbox)
        }
    }

    @AfterEach
    fun cleanup() {
        try {
            transaction(db) {
                SchemaUtils.drop(Outbox, children, roots.snapshotTable, roots)
            }
        } finally {
            DatabaseEncryptionProvider.resetForTesting()
        }
    }

    @Test
    fun `one hook correlates root and child changes and sees the redacted snapshot`() {
        val changes = mutableListOf<AuditResourceChange<TestWriter>>()
        val previousNames = mutableListOf<String?>()
        consume = { change ->
            changes.add(change)
            previousNames.add(roots.snapshotTable.previousSnapshot(change)?.data?.get("name")?.string)
        }
        val outerId = UUID.randomUUID()
        val innerId = UUID.randomUUID()
        val root = AuditRow("draft", secret = "private")
        val rootId = UUID.randomUUID()

        transaction(db) {
            AuditAction.withId(outerId) {
                roots.create(root, rootId, creator)
                assertFalse(roots.save(root, editor))
                val child = ChildRow(rootId, "child")
                AuditAction.withId(innerId) { children.save(child, creator) }
                roots.edit(rootId, editor) { it.name = "published" }
                val childId = child.id
                children.removeAll(listOf(childId), editor)
                assertEquals(childId, changes.last().childId)
            }
            roots.remove(root, editor)
            assertEquals(
                listOf(AuditOperation.CREATE, AuditOperation.CREATE, AuditOperation.UPDATE,
                    AuditOperation.REMOVE, AuditOperation.REMOVE),
                changes.map { it.operation },
            )
            assertEquals(listOf(null, null, "draft", "child", "published"), previousNames)
            assertEquals(listOf(outerId, innerId, outerId, outerId, null), changes.map { it.actionId })
            assertEquals(setOf(rootId), changes.map { it.rootId }.toSet())
            assertEquals(listOf(null, CHILDREN_ID, null, CHILDREN_ID, null), changes.map { it.childPropertyId })
            assertEquals(setOf(NAME_ID, SECRET_ID), changes.first().propertyChanges.toSet())
            assertEquals(listOf(NAME_ID), changes[2].propertyChanges)
            assertEquals(editor, changes[2].writer)
            assertEquals("published", changes[2].data["name"].string)
            assertEquals("published", changes.last().data["name"].string)
            assertFalse("secret" in changes.first().data.entries)
            assertFalse("calculatedLabel" in changes.first().data.entries)
            assertFalse("provenances" in changes.first().data.entries)
            val history = roots.snapshotTable.findHistory(rootId)
            assertEquals(history.map { it.id }, changes.map { it.snapshotId })
            assertEquals(history.map { it.createdAt }, changes.map { it.createdAt })
        }
    }

    @Test
    fun `outbox insert rolls back with a rejected change and with a later outer rollback`() {
        val retainedId = UUID.randomUUID()
        val rejectedId = UUID.randomUUID()
        transaction(db) {
            roots.create(AuditRow("keep"), retainedId, creator)
            val badAction = UUID.randomUUID()
            consume = { change -> check(change.actionId != badAction) }
            assertFailsWith<IllegalStateException> {
                AuditAction.withId(badAction) { roots.create(AuditRow("reject"), rejectedId, creator) }
            }
            roots.edit(retainedId, editor) { it.name = "after rejection" }
        }

        transaction(db) {
            assertNull(roots.findById(rejectedId))
            assertEquals(0L, roots.snapshotTable.countHistory(rejectedId))
            assertEquals("after rejection", roots.getById(retainedId).name)
            roots.removeAll(listOf(retainedId), editor)
            assertEquals(3L, Outbox.selectAll().count())
            rollback()
        }

        transaction(db) {
            val history = roots.snapshotTable.findHistory(retainedId)
            assertEquals(2, history.size)
            assertEquals(2L, Outbox.selectAll().count())
            for (snapshot in history) {
                assertEquals(1L, Outbox.selectAll().where { Outbox.snapshotId eq snapshot.id }.count())
            }
            assertEquals("after rejection", roots.getById(retainedId).name)
        }
    }
}
