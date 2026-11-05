package org.tekfive.keep.vector

import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

/** Shared PostgreSQL instance with pgvector installed in public, independent of disposable test schemas. */
object VectorTestDatabase {
    private val container = PostgreSQLContainer(
        DockerImageName.parse("pgvector/pgvector:0.8.2-pg17").asCompatibleSubstituteFor("postgres"),
    ).apply {
        withDatabaseName("keep_vector_test")
        withUsername("test")
        withPassword("test")
        start()
    }

    private val database = Database.connect(
        url = container.jdbcUrl,
        driver = "org.postgresql.Driver",
        user = container.username,
        password = container.password,
    ).also { database ->
        transaction(database) { exec("CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public") }
    }

    fun connect(): Database = database
}
