package org.tekfive.keep.job.db

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.tekfive.ack.configuration.AckRegistry
import org.tekfive.ack.sources.MapSource
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.db.DbConnection
import org.tekfive.keep.job.BaseJobConfiguration
import org.tekfive.keep.job.Job
import org.tekfive.keep.job.JobContext
import org.tekfive.keep.job.JobCoordinator
import org.tekfive.keep.job.JobLogger
import org.tekfive.keep.job.JobRegistry
import org.tekfive.keep.job.JobSpec
import org.tekfive.keep.job.JobState
import org.tekfive.keep.job.JobTriggerSource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.sql.Types
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

@Testcontainers
class JobRecordCleanerIntegrationTest {

    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:16-alpine")

        @BeforeAll
        @JvmStatic
        fun initSchema() {
            PostgresTestSupport.initSchema(postgres)
            configure()
            DbConnection.startup()
        }

        private fun configure(retention: Map<String, String> = emptyMap()) {
            AckRegistry.clear()
            AckRegistry.addSource(MapSource(mapOf(
                "JDBC_URL" to postgres.jdbcUrl,
                "JDBC_USER" to postgres.username,
                "JDBC_PASSWORD" to postgres.password,
            ) + retention))
        }

        @AfterAll
        @JvmStatic
        fun tearDown() {
            DbConnection.shutdown()
            AckRegistry.clear()
        }
    }

    @BeforeEach
    fun cleanUp() {
        configure()
        PostgresTestSupport.truncateJobsTable(postgres)
    }

    private class RecordingJobContext(job: Job) : JobContext {
        var checkIns = 0
        override val jobId = 1L
        override val startedAt = System.currentTimeMillis()
        override val type = "job-record-cleaner"
        override val createdAt = System.currentTimeMillis()
        override val attempt = 1
        override val maxRetries = 0
        override val estimatedRuntimeSeconds: Int? = null
        override val details: JsonObject? = null
        override val log: JobLogger = JobLogger(job, this, null)

        override fun checkIn(now: Long) {
            checkIns++
        }

        override fun updateDetails(details: JsonObject) = Unit
    }

    /** Bulk-inserts [count] job records of [type] with the given terminal state and end time. */
    private fun insertEndedJobs(type: String, count: Int, state: JobState, endedAt: Long) {
        PostgresTestSupport.getConnection(postgres).use { conn ->
            val sql = """
                INSERT INTO job_records (type, created_at, priority, attempt, state, started_at, ended_at)
                SELECT ?, ?, 0, 1, ?, ?, ?
                FROM generate_series(1, ?)
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, type)
                stmt.setLong(2, endedAt - 1000)
                stmt.setInt(3, state.id)
                stmt.setLong(4, endedAt - 1000)
                stmt.setLong(5, endedAt)
                stmt.setInt(6, count)
                stmt.executeUpdate()
            }
        }
    }

    /** Adds one log line to every job record of [type]. */
    private fun insertLogsForType(type: String) {
        PostgresTestSupport.getConnection(postgres).use { conn ->
            val sql = """
                INSERT INTO job_record_logs (job_record_id, level, message, added_at)
                SELECT id, ?, 'log line', 1
                FROM job_records WHERE type = ?
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setInt(1, JobRecordLogLevel.INFO.id)
                stmt.setString(2, type)
                stmt.executeUpdate()
            }
        }
    }

    private fun countRecords(type: String): Int = count(
        "SELECT count(*) FROM job_records WHERE type = ?",
        type,
    )

    private fun countLogs(type: String): Int = count(
        "SELECT count(*) FROM job_record_logs l JOIN job_records r ON r.id = l.job_record_id WHERE r.type = ?",
        type,
    )

    private fun countAllLogs(): Int = count("SELECT count(*) FROM job_record_logs", null)

    private fun retentionSpec(type: String, maximum: Int?) = object : JobSpec {
        override val jobTypeIdentifier = type
        override val jobDescription = "Retention fixture"
        override val maxSuccessfulExecutionsToKeep = maximum
        override fun createJob(): Job = error("Retention fixture jobs are already completed")
    }

    private fun cleaner(vararg specs: JobSpec): Job = JobRecordCleaner.createJob(
        JobRegistry().apply { specs.forEach(::register) },
    )

    private fun insertJob(type: String, state: JobState, endedAt: Long?, retryAt: Long? = null): Long =
        PostgresTestSupport.getConnection(postgres).use { conn ->
            conn.prepareStatement(
                """
                INSERT INTO job_records (type, created_at, priority, attempt, state, ended_at, retry_at)
                VALUES (?, 1, 0, 1, ?, ?, ?) RETURNING id
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, type)
                statement.setInt(2, state.id)
                if (endedAt == null) statement.setNull(3, Types.BIGINT) else statement.setLong(3, endedAt)
                if (retryAt == null) statement.setNull(4, Types.BIGINT) else statement.setLong(4, retryAt)
                statement.executeQuery().use { result ->
                    result.next()
                    result.getLong(1)
                }
            }
        }

    private fun recordIds(type: String): Set<Long> = PostgresTestSupport.getConnection(postgres).use { conn ->
        conn.prepareStatement("SELECT id FROM job_records WHERE type = ?").use { statement ->
            statement.setString(1, type)
            statement.executeQuery().use { result ->
                buildSet { while (result.next()) add(result.getLong(1)) }
            }
        }
    }

    private fun count(sql: String, argument: String?): Int {
        PostgresTestSupport.getConnection(postgres).use { conn ->
            conn.prepareStatement(sql).use { stmt ->
                if (argument != null) stmt.setString(1, argument)
                stmt.executeQuery().use { rs ->
                    rs.next()
                    return rs.getInt(1)
                }
            }
        }
    }

    @Test
    fun `default retention keeps successful jobs for four hours and other terminal jobs for forty eight hours`() {
        assertRetention(completedMinutes = 240, failedHours = 48)
    }

    @Test
    fun `configured retention uses minutes for successful jobs and hours for other terminal jobs`() {
        configure(mapOf(
            "JOB_RECORD_CLEANER_COMPLETED_KEEP_MINUTES" to "30",
            "JOB_RECORD_CLEANER_FAILED_KEEP_HOURS" to "6",
        ))
        assertRetention(completedMinutes = 30, failedHours = 6)
    }

    @Test
    fun `failed retention default is independent of successful retention`() {
        configure(mapOf("JOB_RECORD_CLEANER_COMPLETED_KEEP_MINUTES" to "30"))
        assertRetention(completedMinutes = 30, failedHours = 48)
    }

    private fun assertRetention(completedMinutes: Int, failedHours: Int) {
        val now = System.currentTimeMillis()
        JobState.terminatedStates.forEach { state ->
            val keepTime = if (state == JobState.COMPLETED) completedMinutes.minutes else failedHours.hours
            insertEndedJobs("expired-$state", 1, state, now - (keepTime + 1.minutes).inWholeMilliseconds)
            insertEndedJobs("retained-$state", 1, state, now - (keepTime - 1.minutes).inWholeMilliseconds)
            insertLogsForType("expired-$state")
            insertLogsForType("retained-$state")
        }

        val cleaner = JobRecordCleaner()
        cleaner.execute(RecordingJobContext(cleaner))

        JobState.terminatedStates.forEach { state ->
            assertEquals(0, countRecords("expired-$state"), "Expired $state records should be deleted")
            assertEquals(1, countRecords("retained-$state"), "Recent $state records should be retained")
            assertEquals(1, countLogs("retained-$state"))
        }
        assertEquals(JobState.terminatedStates.size, countAllLogs())
        assertEquals(JobState.terminatedStates.size, count("SELECT count(*) FROM job_state_transitions", null))
    }

    @Test
    fun `execute deletes aged records and their logs in batches and keeps recent ones`() {
        val now = System.currentTimeMillis()
        val longAgo = now - 60.days.inWholeMilliseconds

        // More records than one batch so the batching loop is exercised.
        insertEndedJobs("old-completed", 2_100, JobState.COMPLETED, longAgo)
        insertEndedJobs("old-failed", 400, JobState.FAILED, longAgo)
        insertEndedJobs("recent-completed", 5, JobState.COMPLETED, now)
        insertLogsForType("old-completed")
        insertLogsForType("recent-completed")

        assertEquals(2_105, countAllLogs())

        val cleaner = JobRecordCleaner()
        val context = RecordingJobContext(cleaner)
        cleaner.execute(context)

        assertEquals(0, countRecords("old-completed"))
        assertEquals(0, countRecords("old-failed"))
        assertEquals(5, countRecords("recent-completed"))
        assertEquals(5, countLogs("recent-completed"))
        assertEquals(5, countAllLogs())
        assertEquals(5, count("SELECT count(*) FROM job_state_transitions", null))
        assertTrue(
            context.checkIns >= 2,
            "Expected a check-in between batches of ${JobRecordCleaner.PURGE_BATCH_SIZE}, got ${context.checkIns}",
        )
    }

    @Test
    fun `execute keeps records that never ended`() {
        val now = System.currentTimeMillis()
        insertEndedJobs("old-completed", 3, JobState.COMPLETED, now - 60.days.inWholeMilliseconds)

        PostgresTestSupport.getConnection(postgres).use { conn ->
            conn.prepareStatement(
                "INSERT INTO job_records (type, created_at, priority, attempt, state) VALUES ('running-job', 1, 0, 1, ?)"
            ).use { stmt ->
                stmt.setInt(1, JobState.RUNNING.id)
                stmt.executeUpdate()
            }
        }

        val cleaner = JobRecordCleaner()
        cleaner.execute(RecordingJobContext(cleaner))

        assertEquals(0, countRecords("old-completed"))
        assertEquals(1, countRecords("running-job"))
    }

    @Test
    fun `count retention keeps newest completions per type and breaks end time ties by id`() {
        val now = System.currentTimeMillis()
        // Insert the newest completion first so id order alone gives the wrong answer.
        val newest = insertJob("cap-three", JobState.COMPLETED, now)
        insertJob("cap-three", JobState.COMPLETED, now - 1.minutes.inWholeMilliseconds)
        val tiedMiddle = insertJob("cap-three", JobState.COMPLETED, now - 1.minutes.inWholeMilliseconds)
        val tiedNewest = insertJob("cap-three", JobState.COMPLETED, now - 1.minutes.inWholeMilliseconds)
        insertJob("cap-three", JobState.COMPLETED, now - 2.minutes.inWholeMilliseconds)
        insertJob("cap-one", JobState.COMPLETED, now - 1.minutes.inWholeMilliseconds)
        val otherNewest = insertJob("cap-one", JobState.COMPLETED, now)
        val cleaner = cleaner(retentionSpec("cap-three", 3), retentionSpec("cap-one", 1))

        cleaner.execute(RecordingJobContext(cleaner))

        assertEquals(setOf(newest, tiedMiddle, tiedNewest), recordIds("cap-three"))
        assertEquals(setOf(otherNewest), recordIds("cap-one"))
    }

    @Test
    fun `zero count removes successes while retaining other states outstanding retries and missing end times`() {
        val now = System.currentTimeMillis()
        val type = "zero-cap"
        insertEndedJobs(type, 3, JobState.COMPLETED, now)
        val retained = JobState.entries.filter { it != JobState.COMPLETED }.mapTo(mutableSetOf()) { state ->
            insertJob(type, state, if (state.terminated) now else null)
        }
        retained += insertJob(type, JobState.COMPLETED, null)
        retained += insertJob(type, JobState.COMPLETED, now, retryAt = now)
        retained += insertJob(type, JobState.FAILED, now - 60.days.inWholeMilliseconds, retryAt = now)
        val cleaner = cleaner(retentionSpec(type, 0))

        cleaner.execute(RecordingJobContext(cleaner))

        assertEquals(retained, recordIds(type))
    }

    @Test
    fun `null and unregistered types keep recent completions and still expire old completions`() {
        val now = System.currentTimeMillis()
        listOf("null-cap", "unregistered").forEach { type ->
            insertEndedJobs(type, 4, JobState.COMPLETED, now)
            insertEndedJobs(type, 2, JobState.COMPLETED, now - 1.days.inWholeMilliseconds)
        }
        val cleaner = cleaner(retentionSpec("null-cap", null))

        cleaner.execute(RecordingJobContext(cleaner))

        assertEquals(4, countRecords("null-cap"))
        assertEquals(4, countRecords("unregistered"))
    }

    @Test
    fun `configured count retains old successes while other terminal states still expire by age`() {
        val now = System.currentTimeMillis()
        insertEndedJobs("below-cap", 2, JobState.COMPLETED, now - 1.days.inWholeMilliseconds)
        insertJob("below-cap", JobState.COMPLETED, now)
        val belowCapRetained = recordIds("below-cap")
        insertEndedJobs("over-cap", 4, JobState.COMPLETED, now - 1.days.inWholeMilliseconds)
        val overCapNewest = recordIds("over-cap").sortedDescending().take(2).toSet()
        JobState.terminatedStates.filter { it != JobState.COMPLETED }.forEach { state ->
            insertEndedJobs("below-cap", 1, state, now - 60.days.inWholeMilliseconds)
            insertEndedJobs("over-cap", 1, state, now - 60.days.inWholeMilliseconds)
        }
        val cleaner = cleaner(retentionSpec("below-cap", 10), retentionSpec("over-cap", 2))

        cleaner.execute(RecordingJobContext(cleaner))

        assertEquals(belowCapRetained, recordIds("below-cap"))
        assertEquals(overCapNewest, recordIds("over-cap"))
    }

    @Test
    fun `count cleanup batches recent records and removes their logs and state history`() {
        val type = "large-count-cap"
        insertEndedJobs(type, 2_105, JobState.COMPLETED, System.currentTimeMillis())
        insertLogsForType(type)
        val retained = recordIds(type).sortedDescending().take(5).toSet()
        assertEquals(2_105, countAllLogs())
        assertEquals(2_105, count("SELECT count(*) FROM job_state_transitions", null))
        val cleaner = cleaner(retentionSpec(type, 5))
        val context = RecordingJobContext(cleaner)

        cleaner.execute(context)

        assertEquals(retained, recordIds(type))
        assertEquals(5, countAllLogs())
        assertEquals(5, count("SELECT count(*) FROM job_state_transitions", null))
        assertTrue(context.checkIns >= 2, "Count cleanup must check in between batches")
    }

    @Test
    fun `scheduled cleaner receives the coordinator registry automatically`() {
        val now = System.currentTimeMillis()
        val type = "scheduled-cleanup-target"
        insertEndedJobs(type, 5, JobState.COMPLETED, now)
        // Make the cleaner due through its normal fixed-interval scheduling path.
        insertEndedJobs(JobRecordCleaner.jobTypeIdentifier, 1, JobState.COMPLETED, now - 2.days.inWholeMilliseconds)
        PostgresTestSupport.getConnection(postgres).use { conn ->
            conn.prepareStatement("UPDATE job_records SET trigger_source = ? WHERE type = ?").use { statement ->
                statement.setInt(1, JobTriggerSource.SCHEDULE.id)
                statement.setString(2, JobRecordCleaner.jobTypeIdentifier)
                statement.executeUpdate()
            }
        }
        val registry = JobRegistry().apply {
            register(retentionSpec(type, 2))
            register(JobRecordCleaner)
        }
        val configuration = object : BaseJobConfiguration() {
            override val dispatchCount = 1
            override val maximumCandidatesBuffer = 2
            override val pollSeconds = 1
            override val maxEstimatedRuntimeRecords = 0
        }
        val coordinator = JobCoordinator("retention-test-worker", registry, configuration)
        coordinator.start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            var completed = false
            while (System.nanoTime() < deadline) {
                completed = count(
                    "SELECT count(*) FROM job_records WHERE type = ? AND state = ${JobState.COMPLETED.id} AND ended_at >= $now",
                    JobRecordCleaner.jobTypeIdentifier,
                ) > 0
                if (completed) break
                Thread.sleep(25)
            }
            assertTrue(completed, "The scheduled cleaner should complete through normal dispatch")
            assertEquals(2, countRecords(type))
        } finally {
            coordinator.stop(waitForStop = true)
        }
    }
}
