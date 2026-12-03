package com.passvault.desktop

import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.VaultRepository
import java.awt.Window
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyStore
import java.security.spec.X509EncodedKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.swing.JOptionPane
import javax.swing.JPasswordField
import javax.swing.JTextField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun configureLocalApi(
    window: Window,
    session: VaultSessionState.Unlocked,
    host: DesktopDeveloperToolsHost,
    vault: VaultRepository,
) {
    host.endpoint()?.let {
        if (confirm(window, "Disable the Local API on port ${it.port}?")) host.disable()
        return
    }
    val storePath = JTextField()
    val password = JPasswordField()
    val clientPath = JTextField()
    val items = JTextField()
    val fields = arrayOf(
        "Broker PKCS#12 file (certificate for 127.0.0.1)", storePath,
        "Keystore password", password,
        "CLI Ed25519 public key file (X.509 DER)", clientPath,
        "Allowed item IDs (comma-separated, up to 20)", items,
    )
    try {
        if (!confirm(window, fields)) return
        val store = Path.of(storePath.text)
        val client = Path.of(clientPath.text)
        val ids = items.text.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val pass = password.password
        val enrollment = try {
            withContext(Dispatchers.IO) {
                val vaultId = vault.getMetadata().getOrThrow().id.value
                val keys = KeyStore.getInstance("PKCS12")
                Files.newInputStream(store).use { keys.load(it, pass) }
                require(keys.aliases().toList().any { keys.isKeyEntry(it) })
                val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                managers.init(keys, pass)
                val tls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
                val bytes = Files.newInputStream(client).use { it.readNBytes(4097) }
                require(bytes.size <= 4096)
                val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(bytes))
                LocalApiEnrollment(tls, key, vaultId, ids)
            }
        } finally {
            pass.fill('\u0000')
        }
        val endpoint = host.enable(session, enrollment) {
            confirm(window, "Allow this CLI key to list the ${ids.size} selected item IDs until vault lock?")
        }
        if (endpoint != null) {
            JOptionPane.showMessageDialog(
                window,
                "Local API enabled on 127.0.0.1:${endpoint.port}\n" +
                    "Broker: ${DesktopDeveloperToolsHost.BROKER}   Client: ${DesktopDeveloperToolsHost.CLIENT}\n" +
                    "Vault: ${enrollment.vault}",
            )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        JOptionPane.showMessageDialog(window, "Unable to enable the Local API. Check the enrollment settings.")
    } finally {
        password.text = ""
    }
}

private fun confirm(window: Window, message: Any): Boolean =
    JOptionPane.showConfirmDialog(window, message, "Local API", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION
