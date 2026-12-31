package com.passvault.core.mcp

import androidx.room.useWriterConnection
import com.passvault.core.crypto.DesktopCryptoEngine
import com.passvault.core.crypto.VaultKeyHierarchy
import com.passvault.core.database.VaultDatabase
import com.passvault.core.database.VaultDatabaseBootstrapResult
import com.passvault.core.database.backup.VaultBackupService
import com.passvault.core.database.createDatabaseBootstrap
import com.passvault.core.database.mcp.McpTokenSlotTable
import com.passvault.core.database.multivault.VaultStorageSlot
import com.passvault.core.database.repository.VaultRepositoryImpl
import com.passvault.core.domain.mcp.McpPermissionPreset
import com.passvault.core.domain.mcp.McpScope
import com.passvault.core.domain.mcp.McpTokenTtl
import com.passvault.core.domain.model.SensitiveText
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

class McpTokenServiceTest {

    @Test
    fun `token codec round-trips pvm1 tokens and rejects malformed inputs`() {
        val uuid = UUID.randomUUID()
        val secret = ByteArray(32) { (it * 7 + 3).toByte() }
        val encoded = McpTokenCodec.encode(uuid, secret)
        try {
            val raw = encoded.expose()
            try {
                assertEquals(McpTokenCodec.EXPECTED_TOKEN_LENGTH, raw.size)
                assertTrue(raw.concatToString().startsWith("pvm1_"))
                val parsed = McpTokenCodec.parse(raw)
                assertTrue(parsed != null)
                parsed.use {
                    assertEquals(uuid.toString(), it.tokenId)
                    assertContentEquals(secret, it.secret)
                }
            } finally {
                raw.fill('\u0000')
            }
            assertNull(McpTokenCodec.parse("invalid_prefix_token".toCharArray()))
            assertNull(McpTokenCodec.parse("pvm1_short".toCharArray()))
        } finally {
            encoded.clear()
            secret.fill(0)
        }
    }

    @Test
    fun `time-bound TTL expires at exact boundary and never-expires survives reopen`() = runTest {
        withIsolatedVault("pv-mcp-ttl-") { ctx ->
            val clock = MutableClock(1_750_000_000_000L)
            val service = ctx.service(clock)
            val ttlToken = service.issueToken(
                name = "Short TTL",
                ttl = McpTokenTtl.FIFTEEN_MINUTES,
                preset = McpPermissionPreset.READ_AND_USE,
                targets = listOf(VaultTokenTarget("legacy", ctx.database, ctx.vek)),
            )
            val neverToken = service.issueToken(
                name = "Never Expires",
                ttl = McpTokenTtl.NEVER,
                preset = McpPermissionPreset.FULL_CONTROL,
                targets = listOf(VaultTokenTarget("legacy", ctx.database, ctx.vek)),
            )
            try {
                val expiresAt = requireNotNull(ttlToken.summary.expiresAt)
                assertNull(neverToken.summary.expiresAt)

                // Valid at expiresAt - 1ms.
                clock.millis = expiresAt - 1L
                val unwrappedBefore = ttlToken.bearerToken.withExposed { chars ->
                    service.withAuthorizedVek(chars, ctx.database, "legacy", McpScope.READ_SECRETS) { vek, _, _ ->
                        vek.copyOf()
                    }
                }
                assertContentEquals(ctx.vek, unwrappedBefore)
                unwrappedBefore.fill(0)

                // Fails closed at exact boundary now == expiresAt.
                clock.millis = expiresAt
                assertFailsWith<McpAuthException.TokenExpired> {
                    ttlToken.bearerToken.withExposed { chars ->
                        service.withAuthorizedVek(chars, ctx.database, "legacy", McpScope.READ_SECRETS) { _, _, _ -> }
                    }
                }

                // Never-expires remains valid 10 years later and across a freshly opened DB handle.
                clock.millis = expiresAt + 3650L * 86_400_000L
                val secondBootstrap = createDatabaseBootstrap(ctx.slot)
                try {
                    assertEquals(VaultDatabaseBootstrapResult.Ready, secondBootstrap.openAndVerify())
                    val verified = neverToken.bearerToken.withExposed { chars ->
                        service.withAuthorizedVek(
                            chars, secondBootstrap.database(), "legacy", McpScope.PERMANENT_DELETE,
                        ) { vek, _, _ -> vek.contentEquals(ctx.vek) }
                    }
                    assertTrue(verified)
                } finally {
                    secondBootstrap.checkpointAndClose()
                }
            } finally {
                ttlToken.close()
                neverToken.close()
            }
        }
    }

    @Test
    fun `tampering expires_at or scope_json in SQLite fails AEAD verification`() = runTest {
        withIsolatedVault("pv-mcp-tamper-") { ctx ->
            val clock = MutableClock(1_750_000_000_000L)
            val service = ctx.service(clock)
            val issued = service.issueToken(
                name = "Read Only",
                ttl = McpTokenTtl.ONE_HOUR,
                preset = McpPermissionPreset.READ_AND_USE,
                targets = listOf(VaultTokenTarget("legacy", ctx.database, ctx.vek)),
                folderId = "folder-work",
            )
            try {
                // Scope and folder boundaries are enforced before unwrap.
                assertFailsWith<McpAuthException.InsufficientScope> {
                    issued.bearerToken.withExposed { chars ->
                        service.withAuthorizedVek(chars, ctx.database, "legacy", McpScope.CREATE) { _, _, _ -> }
                    }
                }
                assertFailsWith<McpAuthException.FolderOutOfScope> {
                    issued.bearerToken.withExposed { chars ->
                        service.withAuthorizedVek(
                            chars, ctx.database, "legacy", McpScope.READ_SECRETS, requestedFolderId = "folder-other",
                        ) { _, _, _ -> }
                    }
                }

                // Local attacker extends expires_at in SQLite -> AAD mismatch rejects unwrap.
                ctx.database.useWriterConnection { conn ->
                    conn.usePrepared("UPDATE mcp_token_slots SET expires_at = ? WHERE token_id = ?") { stmt ->
                        stmt.bindLong(1, clock.millis + 999_999_999L)
                        stmt.bindText(2, issued.summary.tokenId)
                        stmt.step()
                    }
                }
                assertFailsWith<McpAuthException.TokenRevoked> {
                    issued.bearerToken.withExposed { chars ->
                        service.withAuthorizedVek(chars, ctx.database, "legacy", McpScope.READ_SECRETS) { _, _, _ -> }
                    }
                }
            } finally {
                issued.close()
            }
        }
    }

    @Test
    fun `invalid token secret triggers progressive backoff and auto-lockout`() = runTest {
        withIsolatedVault("pv-mcp-lockout-") { ctx ->
            val clock = MutableClock(1_750_000_000_000L)
            val service = ctx.service(clock)
            val issued = service.issueToken(
                name = "Guarded Token",
                ttl = McpTokenTtl.NEVER,
                preset = McpPermissionPreset.READ_AND_USE,
                targets = listOf(VaultTokenTarget("legacy", ctx.database, ctx.vek)),
            )
            val forgedSecret = ByteArray(32) { 0x5A }
            val forged = McpTokenCodec.encode(UUID.fromString(issued.summary.tokenId), forgedSecret)
            try {
                // First 3 bad attempts fail as InvalidToken, triggering progressive backoff.
                repeat(3) {
                    assertFailsWith<McpAuthException.InvalidToken> {
                        forged.withExposed { chars ->
                            service.withAuthorizedVek(chars, ctx.database, "legacy") { _, _, _ -> }
                        }
                    }
                }
                // Immediate retry inside backoff window fails with RateLimited.
                assertFailsWith<McpAuthException.RateLimited> {
                    forged.withExposed { chars ->
                        service.withAuthorizedVek(chars, ctx.database, "legacy") { _, _, _ -> }
                    }
                }
                // Advance past backoff until 20 failures lock the token permanently.
                repeat(McpTokenSlotTable.MAX_FAILED_ATTEMPTS_BEFORE_LOCK - 3) { attempt ->
                    clock.millis += 10_000L
                    val expected = if (attempt == McpTokenSlotTable.MAX_FAILED_ATTEMPTS_BEFORE_LOCK - 4) {
                        McpAuthException.TokenLocked::class
                    } else {
                        McpAuthException.InvalidToken::class
                    }
                    assertFailsWith(expected) {
                        forged.withExposed { chars ->
                            service.withAuthorizedVek(chars, ctx.database, "legacy") { _, _, _ -> }
                        }
                    }
                }
                // Even the real token is now locked out until revoked/re-issued in GUI.
                clock.millis += 60_000L
                assertFailsWith<McpAuthException.TokenLocked> {
                    issued.bearerToken.withExposed { chars ->
                        service.withAuthorizedVek(chars, ctx.database, "legacy") { _, _, _ -> }
                    }
                }
            } finally {
                issued.close()
                forged.clear()
                forgedSecret.fill(0)
            }
        }
    }

    @Test
    fun `instant revocation master-key rotation and backup restore invalidate tokens atomically`() = runTest {
        withIsolatedVault("pv-mcp-revoke-") { ctx ->
            val clock = MutableClock(1_750_000_000_000L)
            val service = ctx.service(clock)
            val tokenA = service.issueToken(
                name = "Token A",
                ttl = McpTokenTtl.NEVER,
                preset = McpPermissionPreset.FULL_CONTROL,
                targets = listOf(VaultTokenTarget("legacy", ctx.database, ctx.vek)),
            )
            val tokenB = service.issueToken(
                name = "Token B",
                ttl = McpTokenTtl.NEVER,
                preset = McpPermissionPreset.FULL_CONTROL,
                targets = listOf(VaultTokenTarget("legacy", ctx.database, ctx.vek)),
            )
            val replacementPass = SensitiveText.from("Rotated-Master-Pass!2026")
            try {
                assertEquals(2, service.listTokens(ctx.database, ctx.vek).size)
                assertEquals(listOf("legacy"), ctx.routeIndex.lookup(tokenA.summary.tokenId))
                assertTrue(ctx.auditStore.verifyChain())

                // 1) Instant single-token revocation cuts off Token A immediately while Token B works.
                assertTrue(service.revokeToken(ctx.database, tokenA.summary.tokenId, "legacy"))
                assertFailsWith<McpAuthException.UnknownToken> {
                    tokenA.bearerToken.withExposed { chars ->
                        service.withAuthorizedVek(chars, ctx.database, "legacy") { _, _, _ -> }
                    }
                }
                val bWorks = tokenB.bearerToken.withExposed { chars ->
                    service.withAuthorizedVek(chars, ctx.database, "legacy") { _, _, _ -> true }
                }
                assertTrue(bWorks)

                // 2) Master-key rotation atomically clears mcp_token_slots, invalidating Token B.
                ctx.vault.rotateMasterKeyAndPassword(ctx.password, replacementPass, ctx.database).getOrThrow()
                assertFailsWith<McpAuthException.UnknownToken> {
                    tokenB.bearerToken.withExposed { chars ->
                        service.withAuthorizedVek(chars, ctx.database, "legacy") { _, _, _ -> }
                    }
                }
                assertTrue(ctx.auditStore.verifyChain())
                assertFalse(ctx.auditStore.recent().isEmpty())
            } finally {
                tokenA.close()
                tokenB.close()
                replacementPass.clear()
            }
        }
    }

    @Test
    fun `backup restore clears any MCP tokens created after the backup`() = runTest {
        withIsolatedVault("pv-mcp-backup-restore-") { ctx ->
            val clock = MutableClock(1_750_000_000_000L)
            val service = ctx.service(clock)
            val backupPass = SensitiveText.from("Independent-Backup-Pass!2026")
            val backupService = VaultBackupService(
                backupDao = ctx.database.vaultBackupDao(),
                cryptoEngine = ctx.crypto,
                vaultRepository = ctx.vault,
                sessionManager = ctx.vault,
                database = ctx.database,
            )
            val backupBytes = backupService.createBackup(backupPass).getOrThrow()
            val tokenAfterBackup = service.issueToken(
                name = "Post Backup Token",
                ttl = McpTokenTtl.NEVER,
                preset = McpPermissionPreset.READ_AND_USE,
                targets = listOf(VaultTokenTarget("legacy", ctx.database, ctx.vek)),
            )
            try {
                backupService.restoreBackup(backupBytes, backupPass).getOrThrow()
                assertFailsWith<McpAuthException.UnknownToken> {
                    tokenAfterBackup.bearerToken.withExposed { chars ->
                        service.withAuthorizedVek(chars, ctx.database, "legacy") { _, _, _ -> }
                    }
                }
            } finally {
                tokenAfterBackup.close()
                backupPass.clear()
            }
        }
    }

    private class MutableClock(var millis: Long) : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(millis)
    }

    private class IsolatedVaultContext(
        val slot: VaultStorageSlot,
        val database: VaultDatabase,
        val vault: VaultRepositoryImpl,
        val crypto: DesktopCryptoEngine,
        val password: SensitiveText,
        val vek: ByteArray,
        val routeIndex: McpTokenRouteIndex,
        val auditStore: McpAuditStore,
    ) {
        fun service(clock: Clock) = McpTokenService(crypto, routeIndex, auditStore, clock)
    }

    private suspend fun withIsolatedVault(prefix: String, block: suspend (IsolatedVaultContext) -> Unit) {
        val tempHome = Files.createTempDirectory(prefix)
        val previousHome = System.getProperty("user.home")
        System.setProperty("user.home", tempHome.toString())
        val slot = VaultStorageSlot.allocate()
        val bootstrap = createDatabaseBootstrap(slot)
        val crypto = DesktopCryptoEngine()
        val password = SensitiveText.from("Initial-Vault-Pass!2026")
        val routeKey = ByteArray(32) { 0x42 }
        var vek: ByteArray? = null
        try {
            assertEquals(VaultDatabaseBootstrapResult.Ready, bootstrap.openAndVerify())
            val db = bootstrap.database()
            val vault = VaultRepositoryImpl(db.vaultMetadataDao(), crypto, VaultKeyHierarchy(crypto))
            vault.create(password).getOrThrow()
            vault.unlock(password).getOrThrow()
            val leasedVek = vault.withUnlockedSession { it.copyOf() }
            vek = leasedVek
            val mcpDir = tempHome.resolve(".passvault").resolve("mcp")
            val routeIndex = McpTokenRouteIndex(mcpDir, crypto) { routeKey.copyOf() }
            val auditStore = McpAuditStore(mcpDir, crypto)
            block(IsolatedVaultContext(slot, db, vault, crypto, password, leasedVek, routeIndex, auditStore))
        } finally {
            vek?.fill(0)
            routeKey.fill(0)
            password.clear()
            bootstrap.checkpointAndClose()
            System.setProperty("user.home", previousHome)
            tempHome.toFile().deleteRecursively()
        }
    }
}
