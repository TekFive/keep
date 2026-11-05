package org.tekfive.keep.job

import org.junit.jupiter.api.Test
import org.tekfive.jfk.JsonObject
import org.junit.jupiter.api.assertThrows
import org.tekfive.keep.json.query.QueryNode
import kotlin.reflect.KClass
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JobRecordRegistryTest {

    @Test
    fun `register stores spec and get retrieves it`() {
        val registry = JobRegistry()
        val spec = TestJobSpec("test-job")
        registry.register(spec)
        assertEquals(spec, registry["test-job"])
    }

    @Test
    fun `get returns null for unknown type`() {
        val registry = JobRegistry()
        assertNull(registry["nonexistent"])
    }

    @Test
    fun `register throws on duplicate type id`() {
        val registry = JobRegistry()
        registry.register(TestJobSpec("test-job"))
        assertThrows<IllegalArgumentException> {
            registry.register(TestJobSpec("test-job"))
        }
    }

    @Test
    fun `jobTypeIds returns registered types`() {
        val registry = JobRegistry()
        registry.register(TestJobSpec("alpha"))
        registry.register(TestJobSpec("beta"))
        val ids = registry.jobTypeIds
        assertTrue(ids.contains("alpha"))
        assertTrue(ids.contains("beta"))
        assertEquals(2, ids.size)
    }

    @Test
    fun `jobTypeIds is empty initially`() {
        val registry = JobRegistry()
        assertTrue(registry.jobTypeIds.isEmpty())
    }

    @Test
    fun `successful execution retention defaults to no count limit`() {
        val registry = JobRegistry()
        val spec = TestJobSpec("default-retention")

        assertNull(spec.maxSuccessfulExecutionsToKeep)
        registry.register(spec)

        assertEquals(spec, registry[spec.jobTypeIdentifier])
        assertNull(registry[spec.jobTypeIdentifier]!!.maxSuccessfulExecutionsToKeep)
    }

    @Test
    fun `register accepts zero successful executions to keep`() {
        val registry = JobRegistry()
        val spec = retentionSpec(0)

        registry.register(spec)

        assertEquals(spec, registry[spec.jobTypeIdentifier])
        assertEquals(0, registry[spec.jobTypeIdentifier]!!.maxSuccessfulExecutionsToKeep)
    }

    @Test
    fun `register accepts a positive successful execution retention limit`() {
        val registry = JobRegistry()
        val spec = retentionSpec(10)

        registry.register(spec)

        assertEquals(spec, registry[spec.jobTypeIdentifier])
        assertEquals(10, registry[spec.jobTypeIdentifier]!!.maxSuccessfulExecutionsToKeep)
    }

    @Test
    fun `register rejects negative successful execution retention without storing the spec`() {
        listOf(-1, Int.MIN_VALUE).forEach { limit ->
            val registry = JobRegistry()
            val spec = retentionSpec(limit)

            assertThrows<IllegalArgumentException> { registry.register(spec) }

            assertNull(registry[spec.jobTypeIdentifier])
            assertTrue(registry.jobTypeIds.isEmpty())
            assertTrue(registry.jobSpecs.isEmpty())
        }
    }

    private fun retentionSpec(limit: Int): JobSpec = object : JobSpec {
        override val jobTypeIdentifier = "retention-job"
        override val jobDescription = "Test successful execution retention registration."
        override val maxSuccessfulExecutionsToKeep = limit
        override fun createJob(): Job = object : Job {
            override fun execute(context: JobContext): JobResult = JobCompleted()
        }
    }
}

internal class TestJobSpec(override val jobTypeIdentifier: String) : JobSpec {
    override val jobDescription = "Test job for registry lookups."
    override val estimateRuntime: Boolean = false
    override val jobPriority: Int? = null
    override val maxRetriesOnFailure: Int = 0
    override val minSecondsBetweenRetries: Int? = null
    override val retryExceptionBaseTypes: List<KClass<out Exception>> = emptyList()
    override fun getEstimatedRuntimeQueries(jobDetails: JsonObject): List<QueryNode> = emptyList()
    override fun createJob(): Job = object : Job {
        override fun execute(context: JobContext): JobResult = JobCompleted()
    }
}
