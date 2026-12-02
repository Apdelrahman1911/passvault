package com.passvault.core.sync.model

/** Null record means a tombstone. Absent field means that field was removed. */
typealias Fields = Map<String, String>

sealed interface MergeResult
class Merged(val fields: Fields?) : RedactedSyncValue(), MergeResult
class SyncConflict(val base: Fields?, val local: Fields?, val remote: Fields?,
    val overlapping: Set<String>) : RedactedSyncValue(), MergeResult

enum class ResolutionPolicy { KEEP_LOCAL, KEEP_REMOTE, KEEP_BOTH_COPY, MANUAL_MERGE }
class Resolution(val primary: Fields?, val copy: Fields? = null) : RedactedSyncValue()

fun SyncConflict.resolve(policy: ResolutionPolicy, manual: Fields? = null): Resolution = when (policy) {
    ResolutionPolicy.KEEP_LOCAL -> Resolution(local)
    ResolutionPolicy.KEEP_REMOTE -> Resolution(remote)
    ResolutionPolicy.KEEP_BOTH_COPY -> if (local == null) Resolution(null, remote) else Resolution(remote, local)
    ResolutionPolicy.MANUAL_MERGE -> Resolution(requireNotNull(manual))
}

fun mergeFields(base: Fields?, local: Fields?, remote: Fields?): MergeResult = when {
    local == remote || remote == base -> Merged(local)
    local == base -> Merged(remote)
    local == null || remote == null || base == null -> SyncConflict(base, local, remote, emptySet())
    else -> mergeConcurrentFields(base, local, remote)
}

private fun mergeConcurrentFields(base: Fields, local: Fields, remote: Fields): MergeResult {
    val merged = mutableMapOf<String, String>()
    val overlaps = mutableSetOf<String>()
    for (key in (base.keys + local.keys + remote.keys).sorted()) {
        val value = when {
            local[key] == remote[key] || remote[key] == base[key] -> local[key]
            local[key] == base[key] -> remote[key]
            else -> { overlaps.add(key); null }
        }
        if (value != null) merged[key] = value
    }
    return if (overlaps.isEmpty()) Merged(merged) else SyncConflict(base, local, remote, overlaps)
}
