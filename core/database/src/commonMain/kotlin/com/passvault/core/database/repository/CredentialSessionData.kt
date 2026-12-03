package com.passvault.core.database.repository

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Accessed only by the serialized operations of one unlocked vault session. */
internal class CredentialSessionData : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CredentialSessionData>

    val identity = Any()
    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    val importSessionId = kotlin.uuid.Uuid.random().toString()
    var enrolledIds: List<String>? = null
    val detachedVersions = mutableMapOf<String, Pair<Long, Long>>()
    private val versions = mutableMapOf<String, Long>()

    private val observed = mutableSetOf<String>()

    fun version(id: String): Long = versions[id] ?: 0L

    fun wasObserved(id: String): Boolean = id in observed
    fun observe(id: String) {
        observed += id
    }

    fun invalidate(id: String) {
        versions[id] = version(id) + 1
        enrolledIds = null
    }
}
