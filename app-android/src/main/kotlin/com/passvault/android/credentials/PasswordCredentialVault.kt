package com.passvault.android.credentials

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.app.slice.Slice
import android.app.slice.SliceSpec
import android.content.Context
import android.credentials.CreateCredentialResponse
import android.credentials.Credential
import android.credentials.GetCredentialResponse
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import androidx.annotation.RequiresApi
import com.passvault.android.R
import com.passvault.android.autofill.AndroidTargetVerifier
import com.passvault.android.autofill.isolateProviderLabel
import com.passvault.provider.ProviderContext
import com.passvault.provider.ProviderPort
import com.passvault.provider.RequestedField
import com.passvault.provider.Target
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.UUID
import kotlin.coroutines.resume

@RequiresApi(34)
@Suppress("DEPRECATION") // Platform CredentialEntry requires android.app.slice.Slice.
internal class PasswordCredentialVault(
    private val context: Context, private val port: ProviderPort, private val passkeys: AndroidPasskeys,
) : CredentialVault {
    override val browserPins = AndroidTargetVerifier.browserPins

    override suspend fun session(): String = port.session().orEmpty()

    override suspend fun choices(
        caller: CredentialCaller?, type: String, constraints: Bundle, create: Boolean,
    ): List<String> = if (supports(type) && (create || session().isNotEmpty())) {
        listOf(UUID.randomUUID().toString())
    } else emptyList()

    private fun supports(type: String) =
        type == Credential.TYPE_PASSWORD_CREDENTIAL || type == PUBLIC_KEY

    override fun presentation(ticket: CredentialTicket, pending: PendingIntent): Slice {
        if (ticket.type == UNLOCK) {
            val root = Slice.Builder(Uri.EMPTY, SliceSpec("AuthenticationAction", 0))
            val hint = "androidx.credentials.provider.authenticationAction.SLICE_HINT_"
            root.addText(context.getString(R.string.provider_unlock), null, listOf(hint + "TITLE"))
            val child = Slice.Builder(root).addHints(listOf(hint + "PENDING_INTENT")).build()
            return root.addAction(pending, child, null).build()
        }
        val prefix = if (ticket.creating) "androidx.credentials.provider.createEntry."
            else "androidx.credentials.provider.credentialEntry."
        val builder = Slice.Builder(Uri.EMPTY, SliceSpec(if (ticket.creating) "CreateEntry" else ticket.type, 1))
        val title = if (ticket.creating) "USER_PROVIDER_ACCOUNT_NAME" else "USER_NAME"
        builder.addText(context.getString(R.string.app_name), null, listOf("${prefix}SLICE_HINT_$title"))
        if (!ticket.creating) {
            val typeLabel = if (ticket.type == PUBLIC_KEY) R.string.provider_passkey else R.string.provider_password
            builder.addText(context.getString(typeLabel), null, listOf("${prefix}SLICE_HINT_TYPE_DISPLAY_NAME"))
            builder.addText(ticket.optionId, null, listOf("${prefix}SLICE_HINT_OPTION_ID"))
        }
        val icon = Icon.createWithResource(context, R.mipmap.ic_launcher)
        builder.addIcon(icon, null, listOf("${prefix}SLICE_HINT_PROFILE_ICON"))
        val child = Slice.Builder(builder).addHints(listOf("${prefix}SLICE_HINT_PENDING_INTENT")).build()
        return builder.addAction(pending, child, null).build()
    }

    override suspend fun get(
        activity: Activity, ticket: CredentialTicket, caller: CredentialCaller,
        data: Bundle, clientDataHash: ByteArray?,
    ): GetCredentialResponse? {
        if (ticket.type == PUBLIC_KEY) return passkeys.get(activity, ticket, caller, data)
        require(clientDataHash == null && ticket.type == Credential.TYPE_PASSWORD_CREDENTIAL)
        val binding = binding(ticket, caller)
        val fields = setOf(RequestedField.USERNAME, RequestedField.PASSWORD)
        val options = port.candidates(binding, fields)
        val index = options.takeIf { it.isNotEmpty() }?.let { choices ->
            choose(activity, displayTarget(caller), choices.map { it.maskedUser })
        }
        return index?.let { selected ->
            port.resolve(binding, options[selected].handle, fields).use { result ->
                val id = requireNotNull(result.values[RequestedField.USERNAME]).concatToString()
                val allowed = data.getStringArrayList(ALLOWED).orEmpty()
                val initial = ticket.candidate.getStringArrayList(ALLOWED).orEmpty()
                require((allowed.isEmpty() || id in allowed) && (initial.isEmpty() || id in initial))
                val bundle = Bundle().apply {
                    putString(ID, id)
                    putString(PASSWORD, requireNotNull(result.values[RequestedField.PASSWORD]).concatToString())
                }
                GetCredentialResponse(Credential(ticket.type, bundle))
            }
        }
    }

    override suspend fun create(
        activity: Activity, ticket: CredentialTicket, caller: CredentialCaller,
        data: Bundle, clientDataHash: ByteArray?,
    ): CreateCredentialResponse? {
        if (ticket.type == PUBLIC_KEY) return passkeys.create(activity, ticket, caller, data)
        require(clientDataHash == null && ticket.type == Credential.TYPE_PASSWORD_CREDENTIAL)
        val binding = binding(ticket, caller)
        val user = requireNotNull(data.getString(ID))
        val password = requireNotNull(data.getString(PASSWORD)).toCharArray()
        val chars = user.toCharArray()
        val preview = try {
            port.propose(binding, chars, password, null)
        } finally {
            password.fill('\u0000')
            chars.fill('\u0000')
        }
        val label = activity.getString(R.string.provider_save_account, isolateProviderLabel(user))
        val approved = preview == null || choose(activity, displayTarget(caller), listOf(label)) != null
        return if (approved) {
            preview?.let { port.commit(binding, it) }
            CreateCredentialResponse(Bundle())
        } else null
    }

    override fun revoke(caller: CredentialCaller?) = port.revoke()

    private fun binding(ticket: CredentialTicket, caller: CredentialCaller): ProviderContext {
        val app = "${caller.installed.packageName}:${caller.installed.signers.sorted().joinToString(",")}"
        val web = caller.origin?.takeIf { it.startsWith("https://") }
        return ProviderContext(Target(web ?: app, web == null), app, ticket.handle, ticket.session)
    }

    private fun displayTarget(caller: CredentialCaller): String = context.getString(
        R.string.provider_credentials_for,
        isolateProviderLabel(caller.origin?.takeIf { it.startsWith("https://") } ?: caller.installed.packageName),
    )

    private suspend fun choose(activity: Activity, title: String, labels: List<String>): Int? =
        suspendCancellableCoroutine { continuation ->
            val dialog = AlertDialog.Builder(activity).setTitle(title)
                .setItems(labels.toTypedArray()) { _, index ->
                    if (continuation.isActive) continuation.resume(index)
                }
                .setOnCancelListener { if (continuation.isActive) continuation.resume(null) }.show()
            continuation.invokeOnCancellation { activity.runOnUiThread { dialog.dismiss() } }
        }

    private companion object {
        const val ID = "androidx.credentials.BUNDLE_KEY_ID"
        const val PASSWORD = "androidx.credentials.BUNDLE_KEY_PASSWORD"
        const val ALLOWED = "androidx.credentials.BUNDLE_KEY_ALLOWED_USER_IDS"
    }
}
