package com.passvault.android.autofill

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.SystemClock
import android.service.autofill.Dataset
import android.service.autofill.FillResponse
import android.text.InputType
import android.view.autofill.AutofillValue
import android.widget.EditText
import android.widget.RemoteViews
import androidx.annotation.RequiresApi
import com.passvault.android.R
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.provider.ProviderContext
import com.passvault.provider.ProviderPort
import com.passvault.provider.RequestedField
import com.passvault.provider.Target
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import java.util.UUID

@RequiresApi(26)
internal class AndroidAutofillVault(
    private val port: ProviderPort,
    private val vault: VaultRepository,
    private val app: Context,
    private val pins: Set<InstalledCaller>,
    private val generator: com.passvault.core.crypto.PasswordGenerator,
    private val ensureVaultReady: suspend () -> Boolean = { true },
) : AutofillVault {
    private data class Bound(
        val context: ProviderContext, val handle: String?, val form: ParsedForm,
    ) {
        override fun toString() = "Bound([redacted])"
    }
    private val appName get() = app.getString(R.string.app_name)
    private val selections = OneUseRequests<Bound>(SystemClock::elapsedRealtime)

    override fun verify(caller: InstalledCaller, form: ParsedForm): AndroidFillTarget? =
        AndroidTargetVerifier.fillTarget(caller, pins, form)

    override suspend fun list(target: AndroidFillTarget, form: ParsedForm): FillSelection {
        val session = port.session() ?: return FillSelection(null, emptyList())
        val context = target.context(session)
        val fields = form.fields.keys.mapNotNull(mapping::get).toSet()
        val choices = mutableListOf<FillChoice>()
        if (FieldRole.NEW_PASSWORD in form.fields) {
            choices.add(FillChoice(app.getString(R.string.provider_generate_password), appName,
                selections.issue(Bound(context, null, form))))
        }
        if (fields.isNotEmpty()) {
            port.candidates(context, fields).take(20 - choices.size).mapTo(choices) {
                FillChoice(it.maskedUser, appName, selections.issue(Bound(context, it.handle, form)))
            }
        }
        return FillSelection(session, choices)
    }

    override suspend fun unlock(activity: Activity, target: AndroidFillTarget, form: ParsedForm): FillResponse? {
        val password = if (ensureVaultReady()) {
            promptVaultPassword(activity, activity.getString(R.string.provider_unlock))
        } else {
            null
        } ?: return null
        val unlocked = try { vault.unlock(password).isSuccess } finally { password.clear() }
        return if (unlocked) selectUnlocked(activity, target, form) else null
    }

    private suspend fun selectUnlocked(activity: Activity, target: AndroidFillTarget, form: ParsedForm): FillResponse? {
        val opened = requireNotNull(port.session())
        return try {
            val choices = list(target, form)
            check(choices.session == opened)
            if (choices.choices.isEmpty()) return null
            val selected = choose(activity, target, choices.choices) ?: return null
            resolve(target, form, opened, selected.handle)?.let { FillResponse.Builder().addDataset(it).build() }
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                if (port.session() == opened) vault.lock()
            }
        }
    }

    @Suppress("DEPRECATION")
    override suspend fun resolve(
        target: AndroidFillTarget, form: ParsedForm, session: String, handle: String,
    ): Dataset? {
        val bound = redeem(target, session, handle)
        require(bound.form == form)
        val fields = form.fields.keys.mapNotNull(mapping::get).toSet()
        val view = RemoteViews(app.packageName, android.R.layout.simple_list_item_1).apply {
            setTextViewText(android.R.id.text1, appName)
        }
        val token = bound.handle
        if (token == null) {
            val value = AutofillValue.forText(generator.generate().getOrThrow())
            val dataset = Dataset.Builder(view).setValue(requireNotNull(form.fields[FieldRole.NEW_PASSWORD]), value)
            form.fields[FieldRole.CONFIRM_PASSWORD]?.let { dataset.setValue(it, value) }
            return dataset.build().takeIf { port.session() == session }
        }
        return port.resolve(bound.context, token, fields).use { result ->
            val dataset = Dataset.Builder(view).setId(selections.issue(Bound(bound.context, result.updateHandle, form)))
            for ((role, id) in form.fields) {
                result.values[mapping[role]]?.let { dataset.setValue(id, AutofillValue.forText(it.concatToString())) }
            }
            if (result.values.isEmpty()) null else dataset.build()
        }
    }

    override suspend fun propose(
        target: AndroidFillTarget, form: ParsedForm, username: CharArray?, password: CharArray, selected: String?,
    ): FillChoice? {
        val session = requireNotNull(session())
        val selection = selected?.let { redeem(target, session, it).also { bound -> require(bound.form == form) } }
        val context = selection?.context ?: target.context(session)
        val preview = port.propose(context, username ?: CharArray(0), password, selection?.handle) ?: return null
        val operation = if (selected == null) R.string.provider_create_account else R.string.provider_update_account
        val user = username?.concatToString().orEmpty()
        return FillChoice(app.getString(operation, isolateProviderLabel(user)), appName,
            selections.issue(Bound(context, preview, form)))
    }

    override suspend fun session() = port.session()

    override suspend fun commit(target: AndroidFillTarget, session: String, handle: String): Boolean {
        val bound = redeem(target, session, handle)
        port.commit(bound.context, requireNotNull(bound.handle))
        return true
    }

    private fun redeem(target: AndroidFillTarget, session: String, handle: String): Bound {
        val bound = requireNotNull(selections.take(handle))
        require(bound.context == target.context(session).copy(document = bound.context.document))
        return bound
    }

    private fun AndroidFillTarget.context(session: String): ProviderContext {
        val identity = "${caller.packageName}:${caller.signers.sorted().joinToString(",")}"
        val target = Target(webOrigin ?: identity, webOrigin == null)
        return ProviderContext(target, identity, UUID.randomUUID().toString(), session)
    }

    private suspend fun choose(
        activity: Activity, target: AndroidFillTarget, choices: List<FillChoice>,
    ): FillChoice? = suspendCancellableCoroutine { continuation ->
        val labels = choices.map {
            activity.getString(R.string.provider_fill_choice, isolateProviderLabel(it.maskedAccount), it.vaultName)
        }.toTypedArray()
        val title = activity.getString(
            R.string.provider_fill_target, isolateProviderLabel(target.webOrigin ?: target.caller.packageName),
        )
        val dialog = AlertDialog.Builder(activity).setTitle(title)
            .setItems(labels) { _, index ->
                if (continuation.isActive) continuation.resume(choices[index])
            }
            .setOnCancelListener { if (continuation.isActive) continuation.resume(null) }.show()
        continuation.invokeOnCancellation { activity.runOnUiThread { dialog.dismiss() } }
    }

    private companion object {
        val mapping = mapOf(
            FieldRole.USERNAME to RequestedField.USERNAME, FieldRole.EMAIL to RequestedField.EMAIL,
            FieldRole.CURRENT_PASSWORD to RequestedField.PASSWORD, FieldRole.OTP to RequestedField.OTP,
        )
    }
}

@RequiresApi(26)
internal suspend fun promptVaultPassword(
    activity: Activity, title: String,
): SensitiveText? = suspendCancellableCoroutine { result ->
    val input = EditText(activity).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        hint = activity.getString(R.string.provider_master_password)
        contentDescription = hint
        isSaveEnabled = false
        importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
    }
    val dialog = AlertDialog.Builder(activity).setTitle(title).setView(input)
        .setPositiveButton(android.R.string.ok) { _, _ ->
            val chars = CharArray(input.length()) { input.text[it] }
            input.text.clear()
            val secret = try { SensitiveText.from(chars) } finally { chars.fill('\u0000') }
            if (result.isActive) result.resume(secret) else secret.clear()
        }.setNegativeButton(android.R.string.cancel) { _, _ ->
            input.text.clear()
            if (result.isActive) result.resume(null)
        }.setOnCancelListener {
            input.text.clear()
            if (result.isActive) result.resume(null)
        }.show()
    result.invokeOnCancellation { activity.runOnUiThread { input.text.clear(); dialog.dismiss() } }
}


/** Isolate each substitution and discard bidi controls that could escape the isolation. */
internal fun isolateProviderLabel(value: String): String =
    value.filterNot { it in bidiControls }.let { "\u2068$it\u2069" }

private val bidiControls = setOf(
    '\u061c', '\u200e', '\u200f', '\u202a', '\u202b', '\u202c', '\u202d', '\u202e',
    '\u2066', '\u2067', '\u2068', '\u2069',
)
