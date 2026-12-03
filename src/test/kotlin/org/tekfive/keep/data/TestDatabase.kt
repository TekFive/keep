package org.tekfive.keep.data

import com.zaxxer.hikari.HikariConfig
import org.jetbrains.exposed.v1.jdbc.Database
import org.testcontainers.containers.PostgreSQLContainer

/**
 * Singleton PostgreSQL container shared across all DB tests. Started once on first access
 * and reused for the entire test run (Testcontainers Singleton pattern).
 */
object TestDatabase {
    private val container = PostgreSQLContainer("postgres:17-alpine").apply {
        withDatabaseName("keep_test")
        withUsername("test")
        withPassword("test")
        start()
    }

    fun poolConfig(schema: String? = null): HikariConfig {
        return HikariConfig().also {
            it.jdbcUrl = container.jdbcUrl
            it.username = container.username
            it.password = container.password
            it.schema = schema
            it.maximumPoolSize = 3
            it.minimumIdle = 0
        }
    }

    fun connect(): Database = Database.connect(
        url = container.jdbcUrl,
        driver = "org.postgresql.Driver",
        user = container.username,
        password = container.password,
    )
}
