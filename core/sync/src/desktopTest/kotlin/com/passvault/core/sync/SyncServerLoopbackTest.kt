package com.passvault.core.sync

import com.passvault.core.sync.transport.SelfHostedSyncTransport
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

class SyncServerLoopbackTest {
    @Test
    fun twoClientsRoundTripAndDeleteThroughTheRealSyncServer() = runBlocking {
        val repoProp = System.getProperty("passvault.repo") ?: return@runBlocking
        val dir = Files.createTempDirectory("pv-sync")
        val token = UUID.randomUUID().toString()
        val namespace = "qualification_" + UUID.randomUUID().toString().replace("-", "")
        val portFile = dir.resolve("port")
        val child = startSyncServer(Path.of(repoProp), dir, token, namespace, portFile)
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!Files.exists(portFile) && child.isAlive && System.nanoTime() < deadline) delay(50)
            val endpoint = "http://127.0.0.1:${Files.readString(portFile).toInt()}"
            val transport = SelfHostedSyncTransport(endpoint, namespace, token)
            assertTrue(transport.healthCheck())
            val fixture = Fixture()
            val alice = SyncEngine(fixture.group, fixture.identity("alice"), fixture.keys, transport)
            val bob = SyncEngine(
                fixture.group, fixture.identity("bob"), fixture.keys,
                SelfHostedSyncTransport(endpoint, namespace, token),
            )
            val value = "synthetic-qualification-value"
            val data = mapOf("item" to mapOf("password" to value))
            val published = alice.sync(null, data, 1)
            val received = bob.sync(null, emptyMap(), 2)
            assertEquals(data, received.items)
            val head = checkNotNull(transport.getManifest("passvault_shared_head_v1"))
            assertFalse(head.bytes.decodeToString().contains(value))
            alice.sync(published.checkpoint, emptyMap(), 3)
            assertTrue(bob.sync(received.checkpoint, received.items, 4).items.isEmpty())
        } finally {
            child.destroy()
            if (!child.waitFor(5, TimeUnit.SECONDS)) {
                child.destroyForcibly()
                child.waitFor(5, TimeUnit.SECONDS)
            }
            dir.toFile().deleteRecursively()
        }
    }

    private fun startSyncServer(root: Path, dir: Path, token: String, namespace: String, portFile: Path): Process =
        ProcessBuilder(
            "node", "--input-type=module", "-e", """
                import { writeFileSync, renameSync } from 'node:fs';
                import { loadConfig } from './sync-server/src/config.js';
                import { TokenAuthenticator } from './sync-server/src/auth.js';
                import { SyncStorage } from './sync-server/src/storage.js';
                import { createSyncServer } from './sync-server/src/server.js';
                const config = loadConfig();
                const token = process.env.PV_QUALIFICATION_TOKEN;
                const authenticator = new TokenAuthenticator([{
                    id: 'qualification', tokenSha256: TokenAuthenticator.hashToken(token),
                    namespaces: [process.env.PV_QUALIFICATION_NAMESPACE],
                    scopes: ['read', 'write', 'write:shared-head']
                }]);
                const storage = new SyncStorage(config.dataDir, config);
                const server = createSyncServer({ config, authenticator, storage });
                server.listen(0, '127.0.0.1', () => {
                    const path = process.env.PV_QUALIFICATION_PORT_FILE;
                    writeFileSync(path + '.tmp', String(server.address().port));
                    renameSync(path + '.tmp', path);
                });
            """.trimIndent(),
        ).directory(root.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).apply {
            environment()["PASSVAULT_SYNC_ALLOW_INSECURE_HTTP"] = "true"
            environment()["PASSVAULT_SYNC_DATA_DIR"] = dir.resolve("storage").toString()
            environment()["PV_QUALIFICATION_TOKEN"] = token
            environment()["PV_QUALIFICATION_NAMESPACE"] = namespace
            environment()["PV_QUALIFICATION_PORT_FILE"] = portFile.toString()
        }.start()
}
