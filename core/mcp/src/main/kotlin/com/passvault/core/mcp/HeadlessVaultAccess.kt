package com.passvault.core.mcp

import com.passvault.core.crypto.CryptoEngine
import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.crypto.PassphraseGenerator
import com.passvault.core.crypto.SecurePasswordGenerator
import com.passvault.core.crypto.UsernameGenerator
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.VaultDatabaseBootstrap
import com.passvault.core.database.VaultDatabaseBootstrapResult
import com.passvault.core.database.attachment.AttachmentRepositoryImpl
import com.passvault.core.database.attachment.LocalAttachmentBlobStore
import com.passvault.core.database.createDatabaseBootstrap
import com.passvault.core.database.item.VaultItemRepository
import com.passvault.core.database.multivault.VaultStorageSlot
import com.passvault.core.database.repository.CredentialRepositoryImpl
import com.passvault.core.database.repository.FolderRepositoryImpl
import com.passvault.core.database.repository.TagRepositoryImpl
import com.passvault.core.database.repository.VaultSessionManager
import com.passvault.core.domain.mcp.McpScope
import com.passvault.core.domain.mcp.McpTokenPolicy
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.LockReason
import com.passvault.core.otp.StandardTotpService
import com.passvault.desktop.security.createOrHardenPrivateDesktopDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import kotlin.time.Clock

internal const val LEGACY_VAULT_HANDLE = "legacy"

/**
 * Ephemeral single-call [VaultSessionManager] constructed around a freshly unwrapped VEK for the
 * duration of one MCP tool invocation. The caller zeros [vek] in `finally` immediately after use.
 */
internal class EphemeralVaultSession(private val vek: ByteArray) : VaultSessionManager {
    override suspend fun <T> withUnlockedSession(block: suspend (ByteArray) -> T): T {
        val copy = vek.copyOf()
        return try {
            block(copy)
        } finally {
            copy.fill(0)
        }
    }

    override suspend fun <T> lockAndRun(reason: LockReason, block: suspend () -> T): T = block()

    override suspend fun matchesMasterPassword(candidate: SensitiveText): Boolean = false
}

/** Per-call unlocked repository bundle bound to an ephemeral VEK lease. */
internal class McpVaultCallContext(
    val handle: String,
    val vaultBaseDirectory: Path,
    val database: VaultDatabase,
    val policy: McpTokenPolicy,
    val tokenId: String,
    val crypto: CryptoEngine,
    val items: VaultItemRepository,
    val credentials: CredentialRepositoryImpl,
    val folders: FolderRepositoryImpl,
    val tags: TagRepositoryImpl,
    val attachments: AttachmentRepositoryImpl,
    val totp: StandardTotpService,
    val passwordGenerator: SecurePasswordGenerator,
    val passphraseGenerator: PassphraseGenerator,
    val usernameGenerator: UsernameGenerator,
    val clock: Clock,
)

/**
 * Opens Desktop vault slot databases headlessly without acquiring the Desktop GUI's
 * `.instance.lock` and without holding any unwrapped VEK in RAM between requests.
 */
class HeadlessVaultRuntime(
    private val baseDirectory: Path = defaultPassVaultDirectory(),
    val crypto: CryptoEngine = DesktopCryptoEngine(),
    val clock: Clock = Clock.System,
    private val bootstrapProvider: ((String) -> VaultDatabaseBootstrap)? = null,
) : AutoCloseable {
    private val bootstrapMutex = Mutex()
    private val bootstraps = LinkedHashMap<String, VaultDatabaseBootstrap>()
    private val mcpDir: Path = baseDirectory.resolve("mcp")

    val routeIndex: McpTokenRouteIndex = McpTokenRouteIndex(mcpDir, crypto) { loadCatalogKey() }
    val auditStore: McpAuditStore = McpAuditStore(mcpDir, crypto)
    val tokenService: McpTokenService = McpTokenService(crypto, routeIndex, auditStore, clock)

    private val totpService = StandardTotpService()
    private val passwordGenerator = SecurePasswordGenerator(crypto)
    private val passphraseGenerator = PassphraseGenerator(crypto)
    private val usernameGenerator = UsernameGenerator(crypto)

    /** Discovers accessible vault handles for [tokenId] via route index with legacy fallback. */
    suspend fun discoverHandlesForToken(tokenId: String): List<String> {
        val indexed = runCatching { routeIndex.lookup(tokenId) }.getOrDefault(emptyList())
        if (indexed.isNotEmpty()) return indexed
        val candidates = mutableListOf<String>()
        if (Files.exists(baseDirectory.resolve("vault.db"), LinkOption.NOFOLLOW_LINKS)) {
            candidates.add(LEGACY_VAULT_HANDLE)
        }
        if (Files.isDirectory(baseDirectory, LinkOption.NOFOLLOW_LINKS)) {
            Files.list(baseDirectory).use { stream ->
                stream.forEach { entry ->
                    val name = entry.fileName.toString()
                    if (name.startsWith("vault-") && Files.exists(entry.resolve("vault.db"))) {
                        candidates.add(name.removePrefix("vault-"))
                    }
                }
            }
        }
        return candidates.distinct().sorted()
    }

    @Suppress("LongParameterList")
    internal suspend fun <T> withVaultCall(
        tokenChars: CharArray,
        vaultHandle: String,
        requiredScope: McpScope?,
        requiredAnyScopes: Set<McpScope> = emptySet(),
        requestedFolderId: String? = null,
        block: suspend (McpVaultCallContext) -> T,
    ): T {
        val bootstrap = openBootstrap(vaultHandle)
        val database = bootstrap.database()
        return tokenService.withAuthorizedVek(
            tokenChars = tokenChars,
            database = database,
            vaultHandle = vaultHandle,
            requiredScope = requiredScope,
            requiredAnyScopes = requiredAnyScopes,
            requestedFolderId = requestedFolderId,
        ) { vek, policy, tokenId ->
            block(buildVaultCallContext(vaultHandle, database, vek, policy, tokenId))
        }
    }

    private fun buildVaultCallContext(
        vaultHandle: String,
        database: VaultDatabase,
        vek: ByteArray,
        policy: McpTokenPolicy,
        tokenId: String,
    ): McpVaultCallContext {
        val session = EphemeralVaultSession(vek)
        val attachmentStore = createAttachmentStore(vaultHandle)
        val attachments = AttachmentRepositoryImpl(
            attachmentDao = database.attachmentDao(),
            credentialDao = database.credentialDao(),
            cryptoEngine = crypto,
            sessionManager = session,
            blobStore = attachmentStore,
        )
        val credentials = CredentialRepositoryImpl(
            credentialDao = database.credentialDao(),
            folderDao = database.folderDao(),
            tagDao = database.tagDao(),
            attachmentDao = database.attachmentDao(),
            passwordHistoryDao = database.passwordHistoryDao(),
            cryptoEngine = crypto,
            sessionManager = session,
            attachmentLifecycleManager = attachments,
        )
        val items = VaultItemRepository(
            database = database,
            session = session,
            crypto = crypto,
            legacy = credentials,
            attachmentLifecycle = attachments,
            clock = clock,
        )
        val folders = FolderRepositoryImpl(database.folderDao(), crypto, session)
        val tags = TagRepositoryImpl(database.tagDao(), crypto, session)
        return McpVaultCallContext(
            handle = vaultHandle,
            vaultBaseDirectory = baseDirectory.toAbsolutePath().normalize(),
            database = database,
            policy = policy,
            tokenId = tokenId,
            crypto = crypto,
            items = items,
            credentials = credentials,
            folders = folders,
            tags = tags,
            attachments = attachments,
            totp = totpService,
            passwordGenerator = passwordGenerator,
            passphraseGenerator = passphraseGenerator,
            usernameGenerator = usernameGenerator,
            clock = clock,
        )
    }

    suspend fun openBootstrap(
        handle: String,
        allowCreate: Boolean = false,
    ): VaultDatabaseBootstrap = bootstrapMutex.withLock {
        bootstraps[handle] ?: run {
            if (!allowCreate && bootstrapProvider == null) {
                val slotRoot = slotDirectory(handle)
                val dbFile = slotRoot.resolve("vault.db")
                val exists = Files.exists(dbFile, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isSymbolicLink(dbFile) &&
                    Files.isRegularFile(dbFile, LinkOption.NOFOLLOW_LINKS)
                if (!exists) throw McpAuthException.UnknownToken()
            }
            val created = bootstrapProvider?.invoke(handle)
                ?: createDatabaseBootstrap(slotForHandle(handle), baseDirectory)
            val status = created.openAndVerify()
            check(status == VaultDatabaseBootstrapResult.Ready) { "Vault database is unavailable" }
            bootstraps[handle] = created
            created
        }
    }

    suspend fun closeAllBootstraps() = bootstrapMutex.withLock {
        bootstraps.values.forEach { bootstrap -> runCatching { bootstrap.checkpointAndClose() } }
        bootstraps.clear()
    }

    override fun close() {
        bootstraps.values.forEach { bootstrap -> runCatching { bootstrap.close() } }
        bootstraps.clear()
    }

    private fun slotDirectory(handle: String): Path =
        if (handle == LEGACY_VAULT_HANDLE) baseDirectory else baseDirectory.resolve("vault-$handle")

    private fun slotForHandle(handle: String): VaultStorageSlot =
        if (handle == LEGACY_VAULT_HANDLE) VaultStorageSlot.Legacy else VaultStorageSlot.restore(handle)

    private fun createAttachmentStore(handle: String): LocalAttachmentBlobStore {
        val slotRoot = slotDirectory(handle)
        val attachmentsRoot = createOrHardenPrivateDesktopDirectory(slotRoot.resolve("attachments"))
        createOrHardenPrivateDesktopDirectory(attachmentsRoot.resolve("objects"))
        createOrHardenPrivateDesktopDirectory(attachmentsRoot.resolve("staging"))
        return LocalAttachmentBlobStore(
            rootPath = attachmentsRoot.toString(),
            availableBytesProvider = { Files.getFileStore(attachmentsRoot).usableSpace },
        )
    }

    private suspend fun loadCatalogKey(): ByteArray = withContext(Dispatchers.IO) {
        val catalogDir = createOrHardenPrivateDesktopDirectory(baseDirectory.resolve("catalog"))
        val lockPath = catalogDir.resolve(".catalog.lock")
        check(!Files.isSymbolicLink(lockPath)) { "Catalog lock must not be a symlink" }
        val channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        val lock = channel.lock()
        try {
            val keyFile = catalogDir.resolve("catalog.key")
            if (Files.exists(keyFile, LinkOption.NOFOLLOW_LINKS)) {
                check(!Files.isSymbolicLink(keyFile) && Files.isRegularFile(keyFile, LinkOption.NOFOLLOW_LINKS))
                Files.readAllBytes(keyFile).also { require(it.size == 32) { "Invalid catalog key length" } }
            } else {
                check(!Files.exists(catalogDir.resolve("catalog.bin"), LinkOption.NOFOLLOW_LINKS)) {
                    "Refusing to overwrite missing catalog.key when catalog.bin already exists"
                }
                check(!Files.exists(mcpDir.resolve("token-routes.bin"), LinkOption.NOFOLLOW_LINKS)) {
                    "Refusing to overwrite missing catalog.key when token-routes.bin already exists"
                }
                val generated = crypto.generateRandom(32).getOrThrow()
                val tmp = catalogDir.resolve("catalog.key.tmp")
                try {
                    Files.deleteIfExists(tmp)
                    writeNewFile0600(tmp, generated)
                    Files.move(tmp, keyFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } finally {
                    runCatching { Files.deleteIfExists(tmp) }
                }
                generated
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { lock.release() }
                runCatching { channel.close() }
            }
        }
    }

    private fun writeNewFile0600(path: Path, bytes: ByteArray) {
        val opts = setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        val ch = if (Files.getFileStore(path.parent).supportsFileAttributeView("posix")) {
            val attrs = PosixFilePermissions.asFileAttribute(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
            Files.newByteChannel(path, opts, attrs)
        } else {
            Files.newByteChannel(path, opts)
        }
        ch.use { channel ->
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) channel.write(buf)
        }
    }

    companion object {
        fun defaultPassVaultDirectory(): Path =
            Path.of(System.getProperty("user.home"), ".passvault")
    }
}
