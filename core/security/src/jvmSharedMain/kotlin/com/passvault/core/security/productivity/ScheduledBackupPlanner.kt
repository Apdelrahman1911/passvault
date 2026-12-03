package com.passvault.core.security.productivity

import java.io.InputStream
import java.security.MessageDigest

data class VerifiedSnapshot(val id: String, val created: Long) {
    override fun toString() = "VerifiedSnapshot([REDACTED])"
}

class ScheduledBackupPlanner(
    private val retentionDays: Int,
    private val maxSnapshots: Int,
    private val minimum: Int = 1,
) {
    init {
        require(retentionDays in 1..3650 && minimum in 1..maxSnapshots)
    }

    fun due(now: Long, lastVerified: Long?, intervalDays: Int): Boolean {
        require(intervalDays in 1..365 && now >= 0)
        return lastVerified == null || now - lastVerified >= intervalDays * 86_400_000L
    }

    /** Call only after authenticating and publishing the new encrypted version. */
    fun prune(verified: List<VerifiedSnapshot>, now: Long): List<String> {
        require(verified.map { it.id }.distinct().size == verified.size)
        require(verified.all { it.created in 0..now })
        val sorted = verified.sortedWith(compareByDescending<VerifiedSnapshot> { it.created }.thenBy { it.id })
        return sorted.filterIndexed { index, snapshot ->
            index >= minimum && (index >= maxSnapshots || now - snapshot.created > retentionDays * 86_400_000L)
        }.asReversed().map { it.id }
    }

    fun verifyChecksum(stream: InputStream, trustedDigest: ByteArray): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var count = stream.read(buffer)
        while (count >= 0) {
            digest.update(buffer, 0, count)
            count = stream.read(buffer)
        }
        return MessageDigest.isEqual(digest.digest(), trustedDigest)
    }
}
