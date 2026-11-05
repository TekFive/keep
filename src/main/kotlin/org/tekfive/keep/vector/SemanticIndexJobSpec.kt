package org.tekfive.keep.vector

import org.jetbrains.exposed.v1.core.Column
import org.tekfive.keep.job.Job
import org.tekfive.keep.job.JobCompleted
import org.tekfive.keep.job.JobContext
import org.tekfive.keep.job.JobResult
import org.tekfive.keep.job.JobSpec

/** Register and schedule this job with the application's coordinator; each execution handles one batch. */
class SemanticIndexJobSpec(
    private val indexer: SemanticIndexer,
    private val property: Column<out String?>,
    private val profile: SemanticProfile? = null,
    private val batchSize: Int = 100,
    override val maxConcurrentJobs: Int = 2,
) : JobSpec {
    init { require(batchSize in 1..1000); require(maxConcurrentJobs > 0) }
    override val jobTypeIdentifier = "keep_semantic_${indexer.binding(property, profile).key}"
    override val jobDescription = "Refresh semantic embeddings for ${property.table.tableName}.${property.name}"
    override val maxRetriesOnFailure = 3
    override val minSecondsBetweenRetries = 30
    override val retryExceptionBaseTypes = listOf(Exception::class)
    override fun createJob(): Job = object : Job {
        override fun execute(context: JobContext): JobResult {
            val result = indexer.processBatch(property, profile, batchSize) { context.checkIn() }
            return JobCompleted(processedCount = result.published.toLong(), totalCount = result.claimed.toLong())
        }
    }
}
