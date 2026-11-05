package org.tekfive.keep.vector

/** Immutable dense vector. Equality compares components, so KEEP property snapshots remain reliable. */
class EmbeddingVector(values: FloatArray) {
    private val components = values.copyOf()
    val dimensions: Int get() = components.size

    init {
        require(dimensions in 1..16000) { "A vector must contain 1 to 16000 components" }
        require(components.all(Float::isFinite)) { "Vector components must be finite" }
    }

    operator fun get(index: Int): Float = components[index]
    fun toFloatArray(): FloatArray = components.copyOf()
    internal val isZero: Boolean get() = components.all { it == 0f }
    override fun equals(other: Any?): Boolean = other is EmbeddingVector && components.contentEquals(other.components)
    override fun hashCode(): Int = components.contentHashCode()
    override fun toString(): String = components.joinToString(",", "[", "]")

    companion object {
        fun of(vararg values: Float): EmbeddingVector = EmbeddingVector(values)
        internal fun parse(value: String): EmbeddingVector {
            require(value.startsWith('[') && value.endsWith(']')) { "Invalid PostgreSQL vector" }
            return EmbeddingVector(value.substring(1, value.lastIndex).split(',').map { it.trim().toFloat() }.toFloatArray())
        }
    }
}

enum class VectorMetric(internal val operator: String, internal val operatorClass: String) {
    COSINE("<=>", "vector_cosine_ops"),
    L2("<->", "vector_l2_ops"),
    /** Distance is the negative inner product: smaller values are closer. */
    INNER_PRODUCT("<#>", "vector_ip_ops");

    internal fun validate(vector: EmbeddingVector) {
        require(this != COSINE || !vector.isZero) { "Cosine distance requires a nonzero vector" }
    }
}
