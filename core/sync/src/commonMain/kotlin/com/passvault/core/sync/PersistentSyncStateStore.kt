package com.passvault.core.sync

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.sync.crypto.SyncWire
import com.passvault.core.sync.model.Fields
import com.passvault.core.sync.model.RedactedSyncValue
import com.passvault.core.sync.model.SignedMembership
import com.passvault.core.sync.model.SyncDeltaOperation
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import okio.FileSystem
import okio.Path
import okio.use

@Serializable
class StoredSyncCheckpoint(
    val revision: Long,
    val epoch: Long,
    val headHash: String,
    val base: Map<String, Fields>,
    val addresses: Map<String, String>,
) : RedactedSyncValue() {
    fun restore() = SyncCheckpoint(revision, epoch, headHash, base, addresses)

    fun encode(): ByteArray = SyncWire.encode(this)

    companion object {
        fun from(pin: SyncCheckpoint) =
            StoredSyncCheckpoint(pin.revision, pin.epoch, pin.headHash, pin.base, pin.addresses)

        fun decode(bytes: ByteArray): StoredSyncCheckpoint = SyncWire.decode(bytes)
    }
}

@Serializable
class SyncProviderConfiguration(val provider: String, val endpoint: String?, val options: Map<String, String>) :
    RedactedSyncValue()

@Serializable
class PendingSyncChange(val changeId: String, val objectId: String, val kind: SyncDeltaOperation, val fields: Fields?) :
    RedactedSyncValue()

@Serializable
data class PersistentSyncState(
    val checkpoint: StoredSyncCheckpoint? = null,
    val membershipHistory: List<SignedMembership> = emptyList(),
    val epochRoots: Map<Long, ByteArray> = emptyMap(),
    val trustedPeerKeys: Map<String, ByteArray> = emptyMap(),
    val provider: SyncProviderConfiguration? = null,
    val pendingChanges: List<PendingSyncChange> = emptyList(),
) : RedactedSyncValue()

/** Use one instance per vault file. Publish the local vault transaction before acknowledging queued changes. */
class PersistentSyncStateStore(
    private val path: Path,
    private val vaultId: String,
    private val crypto: CryptoEngine,
    private val fileSystem: FileSystem = FileSystem.SYSTEM,
) {
    private val mutex = Mutex()
    private val aad = "passvault/sync/local-state/v1/$vaultId".encodeToByteArray()

    suspend fun load(vaultKey: ByteArray): PersistentSyncState = mutex.withLock { read(vaultKey) }

    suspend fun update(
        vaultKey: ByteArray,
        transform: (PersistentSyncState) -> PersistentSyncState,
    ): PersistentSyncState = mutex.withLock {
        val previous = read(vaultKey)
        val next = transform(previous)
        val lineageIds = next.membershipHistory.map { it.revision.vaultId }.distinct()
        require(lineageIds.size <= 1) { "Sync membership history must belong to a single vault lineage" }
        val priorVaultId = previous.membershipHistory.firstOrNull()?.revision?.vaultId
        if (priorVaultId != null && lineageIds.isNotEmpty()) {
            require(lineageIds.single() == priorVaultId) { "Sync vault lineage cannot change" }
        }
        if (previous.membershipHistory.isNotEmpty()) {
            require(next.membershipHistory.size >= previous.membershipHistory.size) {
                "Sync membership history cannot shrink"
            }
            require(
                previous.membershipHistory.indices.all { idx ->
                    next.membershipHistory[idx].hash == previous.membershipHistory[idx].hash
                },
            ) { "Sync membership history must extend prior lineage monotonically" }
        }
        require(next.pendingChanges.map { it.changeId }.distinct().size == next.pendingChanges.size)
        write(vaultKey, next)
        next
    }

    suspend fun enqueue(vaultKey: ByteArray, change: PendingSyncChange): PersistentSyncState =
        update(vaultKey) { state ->
            val queued = state.pendingChanges.firstOrNull { it.changeId == change.changeId }
            if (queued == null) state.copy(pendingChanges = state.pendingChanges + change) else {
                require(queued.objectId == change.objectId && queued.kind == change.kind)
                require(queued.fields == change.fields)
                state
            }
        }

    suspend fun acknowledge(vaultKey: ByteArray, pin: SyncCheckpoint, changeIds: Set<String>): PersistentSyncState =
        update(vaultKey) { state ->
            val previous = state.checkpoint
            require(previous == null || pin.epoch >= previous.epoch && pin.revision >= previous.revision)
            require(previous == null || pin.revision != previous.revision || pin.headHash == previous.headHash)
            state.copy(
                checkpoint = StoredSyncCheckpoint.from(pin),
                pendingChanges = state.pendingChanges.filterNot { it.changeId in changeIds },
            )
        }

    private suspend fun read(vaultKey: ByteArray): PersistentSyncState {
        val metadata = fileSystem.metadataOrNull(path) ?: return PersistentSyncState()
        require(metadata.isRegularFile && metadata.symlinkTarget == null)
        val bytes = fileSystem.read(path) {
            require(!request(MAX_FILE + 1))
            readByteArray()
        }
        require(bytes.size > NONCE_BYTES)
        val key = key(vaultKey)
        val plain = try {
            crypto.decrypt(bytes.copyOfRange(NONCE_BYTES, bytes.size), bytes.copyOf(NONCE_BYTES), key, aad).getOrThrow()
        } finally {
            crypto.secureWipe(key)
        }
        return try {
            SyncWire.decode<PersistentSyncState>(plain)
        } finally {
            crypto.secureWipe(plain)
        }
    }

    private suspend fun write(vaultKey: ByteArray, state: PersistentSyncState) {
        val plain = SyncWire.encode(state)
        val encrypted = try {
            require(plain.size <= MAX_PLAIN)
            val key = key(vaultKey)
            try {
                crypto.encrypt(plain, key, aad).getOrThrow()
            } finally {
                crypto.secureWipe(key)
            }
        } finally {
            crypto.secureWipe(plain)
        }
        val parent = requireNotNull(path.parent)
        val temporary = parent / (path.name + ".pending")
        try {
            fileSystem.createDirectories(parent)
            fileSystem.delete(temporary)
            fileSystem.openReadWrite(temporary, mustCreate = true).use { handle ->
                handle.write(0, encrypted.nonce, 0, NONCE_BYTES)
                handle.write(NONCE_BYTES.toLong(), encrypted.ciphertext, 0, encrypted.ciphertext.size)
                handle.flush()
            }
            fileSystem.atomicMove(temporary, path)
        } finally {
            encrypted.clear()
            fileSystem.delete(temporary)
        }
    }

    private suspend fun key(vaultKey: ByteArray): ByteArray =
        crypto.deriveSubkey(vaultKey, "passvault/sync/local-state/v1/$vaultId").getOrThrow()

    private companion object {
        const val NONCE_BYTES = 24
        const val MAX_PLAIN = 8 * 1024 * 1024
        const val MAX_FILE = MAX_PLAIN + 128L
    }
}
