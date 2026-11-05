package org.tekfive.keep.job.db

import org.tekfive.keep.json.query.QueryNode
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.tekfive.ack.Ack
import org.tekfive.ack.ackNamespace
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.db.db
import org.tekfive.keep.job.Job
import org.tekfive.keep.job.JobCompleted
import org.tekfive.keep.job.JobContext
import org.tekfive.keep.job.JobResult
import org.tekfive.keep.job.JobRegistry
import org.tekfive.keep.job.JobState
import org.tekfive.keep.job.schedule.FixedIntervalJobSpec
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Periodically deletes terminated (completed) job records from [JobRecordsTable] along with their
 * associated log lines in [JobRecordLogsTable].
 *
 * Retention is split by outcome: [JobState.COMPLETED] (succeeded) records are kept for
 * [completedKeepMinutesAck] minutes (default: 240 minutes / 4 hours), while the other terminal
 * states (failed, cancelled, timed out, etc.) are kept for [failedKeepHoursAck] hours (default: 48).
 * Age is measured from [JobRecordsTable.endedAt] — when the job reached its terminal
 * state; records without an end time are never purged.
 * Registered specs may also cap successful history with
 * [org.tekfive.keep.job.JobSpec.maxSuccessfulExecutionsToKeep]. The newest completed records
 * are retained up to that count regardless of age, overriding [completedKeepMinutesAck] for that
 * type's successes only. Zero retains no successes.
 *
 * [JobRecordLogsTable] references [JobRecordsTable] without an ON DELETE cascade, so the log rows
 * for the purged records are deleted first, then the records themselves.
 *
 * Purging runs in transactions of [PURGE_BATCH_SIZE] records so that a large backlog neither
 * exceeds the JDBC driver's bind-parameter limit nor holds locks for the whole run.
 */
class JobRecordCleaner(private val registry: JobRegistry? = null) : Job {

    companion object : FixedIntervalJobSpec {
        override val jobDescription = "Deletes expired job records and their logs."
        override val estimateRuntime = false
        override val jobPriority: Int? = null
        override val maxRetriesOnFailure: Int = 0
        override val minSecondsBetweenRetries: Int? = null
        override val retryExceptionBaseTypes: List<KClass<out Exception>> = emptyList()

        override fun getEstimatedRuntimeQueries(jobDetails: JsonObject): List<QueryNode> = emptyList()

        override fun createJob(): Job = JobRecordCleaner()

        override fun createJob(registry: JobRegistry): Job = JobRecordCleaner(registry)

        override val intervalSecondsProperty: Ack<Long>
            get() = Ack.long("FIXED_INTERVAL_SECONDS", 24L * 60 * 60, namespace = ackNamespace(getNamespaceClass()), description = "Interval in seconds between job-record cleanup runs.")

        val completedKeepMinutesAck = Ack.int("COMPLETED_KEEP_MINUTES", 240, min = 0,
            namespace = "JOB_RECORD_CLEANER",
            description = "Age in minutes after which successfully completed job records (and their logs) are deleted. Defaults to 240 minutes (4 hours).")

        val failedKeepHoursAck = Ack.int("FAILED_KEEP_HOURS", 48, min = 0,
            namespace = "JOB_RECORD_CLEANER",
            description = "Age in hours after which failed job records (failed, cancelled, timed out, etc.) and their logs are deleted. Defaults to 48 hours.")

        private val failedStates = JobState.terminatedStates.filter { it != JobState.COMPLETED }

        /**
         * Ids deleted per transaction. Deleting every purgeable id at once would exceed the JDBC
         * driver's 65,535 bind-parameter limit on a backlog of any size, and would hold locks on
         * the whole purge set for the length of the job.
         */
        const val PURGE_BATCH_SIZE = 1000
    }

    override fun execute(context: JobContext): JobResult {
        val now = System.currentTimeMillis()
        val completedCutoffAt = now - completedKeepMinutesAck().minutes.inWholeMilliseconds
        val failedCutoffAt = now - failedKeepHoursAck().hours.inWholeMilliseconds
        val successfulRetentionLimits = registry?.jobSpecs.orEmpty().mapNotNull { spec ->
            spec.maxSuccessfulExecutionsToKeep?.let { maximum ->
                require(maximum >= 0) { "maxSuccessfulExecutionsToKeep must be non-negative for ${spec.jobTypeIdentifier}." }
                spec.jobTypeIdentifier to maximum
            }
        }
        val completedAgeRetention = if (successfulRetentionLimits.isEmpty()) Op.TRUE
            else JobRecordsTable.type notInList successfulRetentionLimits.map { it.first }

        var recordsDeleted = 0
        var logsDeleted = 0

        fun purgeBatches(selectIds: () -> List<Long>) {
            while (true) {
                val batch = db {
                    val purgeIds = selectIds()
                    if (purgeIds.isNotEmpty()) {
                        // Logs reference job records without a cascade, so remove them before their records.
                        logsDeleted += JobRecordLogsTable.deleteWhere { JobRecordLogsTable.jobRecordId inList purgeIds }
                        recordsDeleted += JobRecordsTable.deleteWhere { JobRecordsTable.id inList purgeIds }
                    }
                    purgeIds.size
                }
                if (batch < PURGE_BATCH_SIZE) break
                context.checkIn()
            }
        }

        purgeBatches {
            JobRecordsTable.select(JobRecordsTable.id).where {
                JobRecordsTable.retryAt.isNull() and JobRecordsTable.endedAt.isNotNull() and (
                    ((JobRecordsTable.state eq JobState.COMPLETED) and completedAgeRetention and
                        (JobRecordsTable.endedAt lessEq completedCutoffAt)) or
                        ((JobRecordsTable.state inList failedStates) and (JobRecordsTable.endedAt lessEq failedCutoffAt))
                )
            }.limit(PURGE_BATCH_SIZE).map { it[JobRecordsTable.id] }
        }

        for ((type, maximum) in successfulRetentionLimits) {
            purgeBatches {
                JobRecordsTable.select(JobRecordsTable.id).where {
                    (JobRecordsTable.type eq type) and (JobRecordsTable.state eq JobState.COMPLETED) and
                        JobRecordsTable.endedAt.isNotNull() and JobRecordsTable.retryAt.isNull()
                }.orderBy(JobRecordsTable.endedAt to SortOrder.DESC, JobRecordsTable.id to SortOrder.DESC)
                    .limit(PURGE_BATCH_SIZE).offset(maximum.toLong()).map { it[JobRecordsTable.id] }
            }
        }

        if (recordsDeleted > 0) {
            context.log.info("Deleted $recordsDeleted terminated job records and $logsDeleted job record logs.")
        }

        return JobCompleted()
    }
}
