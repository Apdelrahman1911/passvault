package com.passvault.desktop

import com.passvault.core.devtools.localapi.BrokerOperationKind
import com.passvault.core.devtools.localapi.BrokerOperationRequest
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.desktop.provider.NativeEnvelope
import java.awt.Window
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyStore
import java.security.spec.X509EncodedKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.swing.JPasswordField
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JTextField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

internal suspend fun configureLocalApi(
    window: Window,
    session: VaultSessionState.Unlocked,
    host: DesktopDeveloperToolsHost,
    vault: VaultRepository,
    operations: DesktopVaultOperations,
    desiredEnabled: Boolean? = null,
    auditEntries: Int? = null,
) {
    if (!host.isCurrent(session)) return
    val status = host.status.value
    when {
        status != null && desiredEnabled != true ->
            confirmRevocation(window, DesktopDialogText(), host, status, auditEntries)
        status == null && desiredEnabled != false -> enrollLocalApi(window, session, host, vault, operations)
    }
}

private suspend fun enrollLocalApi(
    window: Window,
    session: VaultSessionState.Unlocked,
    host: DesktopDeveloperToolsHost,
    vault: VaultRepository,
    operations: DesktopVaultOperations,
) {
    val text = DesktopDialogText()
    val title = text.text("Local API", "واجهة البرمجة المحلية")
    val active = { host.isCurrent(session) }
    val form = LocalApiForm(text)
    try {
        if (!text.confirm(window, form.fields, title, active)) return
        val enrollment = form.read(vault, operations) { request -> approveOperation(window, request) }
        val approved = text.confirm(window, enrollmentPrompt(text, enrollment), title, active)
        if (approved) {
            val endpoint = requireNotNull(withContext(Dispatchers.IO) { host.enable(session, enrollment) { true } })
            val address = text.identifier("127.0.0.1:${endpoint.port}")
            val broker = text.identifier(DesktopDeveloperToolsHost.BROKER)
            val client = text.identifier(DesktopDeveloperToolsHost.CLIENT)
            val id = text.identifier(enrollment.vault)
            text.notice(window, text.text(
                "Local API enabled on $address\nBroker $broker   Client $client\nVault $id",
                "تم تفعيل الواجهة المحلية على $address\nالوسيط $broker   العميل $client\nالخزنة $id",
            ), title)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        if (active()) text.notice(window, text.text(
            "Unable to enable the Local API. Check the enrollment settings.",
            "تعذر تفعيل الواجهة المحلية. تحقق من إعدادات التسجيل.",
        ), title)
    } finally {
        form.clear()
    }
}

private fun confirmRevocation(
    window: Window,
    text: DesktopDialogText,
    host: DesktopDeveloperToolsHost,
    status: LocalApiStatus,
    auditEntries: Int?,
) {
    val endpoint = text.identifier("127.0.0.1:${status.address.port}")
    val client = text.identifier(DesktopDeveloperToolsHost.CLIENT)
    val vault = text.identifier(status.vault)
    val count = status.items.size
    val audit = auditEntries?.let { entries ->
        text.text("Redacted audit entries: $entries", "سجلات التدقيق المنقحة: $entries")
    }
    val scope = text.text(
        "Local API listening on $endpoint\nClient $client · Vault $vault · $count items",
        "الواجهة المحلية تستمع على $endpoint\nالعميل $client · الخزنة $vault · $count عناصر",
    )
    val action = text.text("Revoke the CLI client and stop the listener?", "هل تريد إلغاء تسجيل العميل وإيقاف الواجهة؟")
    val details = listOfNotNull(scope, audit, action).joinToString("\n")
    if (text.confirm(window, details, text.text("Local API", "واجهة البرمجة المحلية")) {
            host.isCurrent(status.session) && host.status.value === status
        }) {
        host.revoke(status)
    }
}

private fun enrollmentPrompt(text: DesktopDialogText, enrollment: LocalApiEnrollment): String {
    val count = enrollment.items.size
    return text.text(
        "Allow this CLI key to request access to $count selected items until the vault locks?",
        "هل تسمح لمفتاح عميل سطر الأوامر بطلب الوصول إلى $count من العناصر المحددة حتى قفل الخزنة؟",
    )
}

private class LocalApiForm(text: DesktopDialogText) {
    private val storePath = JTextField(30)
    private val password = JPasswordField(30)
    private val clientPath = JTextField(30)
    private val items = JTextField(30)
    private val environment = JTextArea(4, 30)
    private val loopback = text.identifier("127.0.0.1")
    private val pkcs = text.identifier("PKCS#12")
    private val ed = text.identifier("Ed25519")
    private val der = text.identifier("X.509 DER")

    val fields = arrayOf<Any>(
        text.label(text.text("Broker $pkcs file (certificate for $loopback)", "ملف الوسيط $pkcs (شهادة لـ $loopback)")),
        storePath,
        text.label(text.text("Keystore password", "كلمة مرور مخزن المفاتيح")), password,
        text.label(text.text("CLI $ed public key file ($der)", "ملف المفتاح العام لعميل سطر الأوامر $ed ($der)")),
        clientPath,
        text.label(text.text("Allowed item IDs (comma-separated, up to 20)", "معرّفات العناصر المسموح بها، حتى ٢٠")),
        items,
        text.label(text.text(
            "Optional environment binding (JSON: command, references, rawOutput)",
            "ربط بيئة اختياري بصيغة ${text.identifier("JSON: command, references, rawOutput")}",
        )), JScrollPane(environment),
    )

    suspend fun read(
        vault: VaultRepository, operations: DesktopVaultOperations, approve: (BrokerOperationRequest) -> Boolean,
    ): LocalApiEnrollment {
        val store = Path.of(storePath.text)
        val client = Path.of(clientPath.text)
        val ids = items.text.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val env = environment.text.trim()
        val pass = password.password
        return try {
            withContext(Dispatchers.IO) {
                val vaultId = vault.getMetadata().getOrThrow().id.value
                val tls = localTls(store, pass)
                val bytes = Files.newInputStream(client).use { it.readNBytes(4097) }
                require(bytes.size <= 4096)
                val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(bytes))
                val bindings = operations.enroll(vaultId, ids, parseEnvironment(env))
                LocalApiEnrollment(tls, key, vaultId, ids, bindings, approve)
            }
        } finally {
            pass.fill('\u0000')
        }
    }

    fun clear() { password.text = "" }
}

private fun parseEnvironment(value: String): JsonObject? = value.takeIf { it.isNotEmpty() }?.let {
    require(it.length <= 60_000)
    NativeEnvelope.validateKeys(it, maxDepth = 8)
    Json.parseToJsonElement(it).jsonObject
}

private fun localTls(path: Path, password: CharArray): SSLContext {
    val keys = KeyStore.getInstance("PKCS12")
    Files.newInputStream(path).use { keys.load(it, password) }
    require(keys.aliases().toList().any { keys.isKeyEntry(it) })
    val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
    managers.init(keys, password)
    return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
}

private fun approveOperation(window: Window, request: BrokerOperationRequest): Boolean {
    val text = DesktopDialogText()
    val heading = text.text("Allow this Local API request?", "هل تسمح بطلب الواجهة المحلية هذا؟")
    val operation = operationLabel(text, request.kind)
    val scope = text.identifier("${request.client} / ${request.vault}")
    val privateFields = setOf("password", "challenge")
    val parameters = request.arguments.entries.filterNot { it.key in privateFields }
        .joinToString("\n") { (key, value) -> text.identifier("$key = $value") }
    val detail = JTextArea("$operation\n$scope\n$parameters", 8, 44).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
    }
    val title = text.text("Local API", "الواجهة المحلية")
    return text.confirm(window, arrayOf<Any>(text.label(heading), JScrollPane(detail)), title)
}

private fun operationLabel(text: DesktopDialogText, kind: BrokerOperationKind): String = when (kind) {
    BrokerOperationKind.FIELD -> text.text("Read an item field", "قراءة حقل من عنصر")
    BrokerOperationKind.TOTP -> text.text("Generate a one-time code", "إنشاء رمز لمرة واحدة")
    BrokerOperationKind.SEARCH -> text.text("Search enrolled items", "البحث في العناصر المسجلة")
    BrokerOperationKind.EXPIRATIONS -> text.text("Check expiry dates", "التحقق من تواريخ انتهاء الصلاحية")
    BrokerOperationKind.GIT -> text.text(
        "Git credential request", "طلب بيانات اعتماد ${text.identifier("Git")}",
    )
    BrokerOperationKind.SSH_LIST -> text.text("List SSH keys", "عرض مفاتيح ${text.identifier("SSH")}")
    BrokerOperationKind.SSH_SIGN -> text.text(
        "Sign with an SSH key", "التوقيع بمفتاح ${text.identifier("SSH")}",
    )
    BrokerOperationKind.ENV_RESOLVE -> text.text(
        "Resolve environment variables", "جلب قيم متغيرات البيئة",
    )
    BrokerOperationKind.MCP_CALL -> text.text("Call an MCP tool", "استدعاء أداة ${text.identifier("MCP")}")
}
