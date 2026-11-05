package org.tekfive.keep.vector

/** An embedding space. Change model/preprocessing revisions when their output changes. */
data class SemanticProfile(
    val id: String,
    val dimensions: Int,
    val metric: VectorMetric = VectorMetric.COSINE,
    val model: String = id,
    val modelRevision: String = "1",
    val preprocessingVersion: String = "1",
    val index: HnswIndexOptions? = null,
) {
    init {
        require(listOf(id, model, modelRevision, preprocessingVersion).all { it.isNotBlank() && '\u0000' !in it })
        require(dimensions in 1..16000)
        require(index == null || dimensions <= 2000) { "HNSW vector indexes support at most 2000 dimensions" }
    }

    internal val fingerprint: String get() = vectorDigest(listOf(id, model, modelRevision, preprocessingVersion, dimensions, metric).joinToString("\u0000"))
    internal fun validate(vector: EmbeddingVector) {
        require(vector.dimensions == dimensions) { "Profile $id requires $dimensions dimensions, got ${vector.dimensions}" }
        metric.validate(vector)
    }
}

/** Application-owned inference. Implement query and document modes for the declared model. */
interface EmbeddingProvider {
    val model: String
    val modelRevision: String
    fun embedDocuments(texts: List<String>): List<EmbeddingVector>
    fun embedQuery(text: String): EmbeddingVector
}

/** Explicit runtime wiring; credentials and provider SDKs remain application-owned. */
class EmbeddingProviders {
    private val providers = java.util.concurrent.ConcurrentHashMap<String, EmbeddingProvider>()
    fun register(profile: SemanticProfile, provider: EmbeddingProvider): EmbeddingProviders = apply {
        require(provider.model == profile.model && provider.modelRevision == profile.modelRevision) { "Embedding provider does not match profile ${profile.id}" }
        check(providers.putIfAbsent(profile.fingerprint, provider) == null) { "A provider is already registered for ${profile.id}" }
    }
    internal fun get(profile: SemanticProfile): EmbeddingProvider = providers[profile.fingerprint]
        ?: error("No embedding provider registered for ${profile.id}")
}

enum class VectorSearchMode { EXACT, APPROXIMATE }

data class VectorSearchOptions(
    val mode: VectorSearchMode = VectorSearchMode.EXACT,
    val efSearch: Int = 100,
    val maxScanTuples: Int = 20000,
) {
    init { require(efSearch in 1..1000); require(maxScanTuples > 0) }
}

data class SimilarityMatch<D>(val record: D, val distance: Double, val profile: SemanticProfile)
