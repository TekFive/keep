package org.tekfive.keep.schema

/** The stored spelling of an identifier on PostgreSQL's standard UTF-8, 63-byte configuration. */
internal fun truncatePostgresIdentifier(identifier: String): String {
    val bytes = identifier.toByteArray(Charsets.UTF_8)
    if (bytes.size <= 63) return identifier
    var end = 63
    // PostgreSQL clips at a character boundary, never in the middle of a UTF-8 sequence.
    while (bytes[end].toInt() and 0xc0 == 0x80) end--
    return String(bytes, 0, end, Charsets.UTF_8)
}
