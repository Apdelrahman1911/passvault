package com.passvault.android.autofill

import android.app.Activity
import android.app.AlertDialog
import android.os.SystemClock
import android.service.autofill.Dataset
import android.service.autofill.FillResponse
import android.text.InputType
import android.view.autofill.AutofillValue
import android.widget.EditText
import android.widget.RemoteViews
import androidx.annotation.RequiresApi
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
    private val packageName: String,
    private val pins: Set<InstalledCaller>,
    private val generator: com.passvault.core.crypto.PasswordGenerator,
) : AutofillVault {
    private data class Bound(
        val context: ProviderContext, val handle: String?, val form: ParsedForm,
    )
    private val selections = OneUseRequests<Bound>(SystemClock::elapsedRealtime)

    override fun verify(caller: InstalledCaller, form: ParsedForm): AndroidFillTarget? {
        if (form.origins.isEmpty()) return AndroidFillTarget(caller, null).takeUnless { caller in pins }
        val web = form.origins.singleOrNull()?.let {
            AndroidTargetVerifier.browserOrigin(caller, pins, it, form.origins)
        }
        return web?.let { AndroidFillTarget(caller, it) }
    }

    override suspend fun list(target: AndroidFillTarget, form: ParsedForm): FillSelection {
        val session = port.session() ?: return FillSelection(null, emptyList())
        val context = target.context(session)
        val fields = form.fields.keys.mapNotNull(mapping::get).toSet()
        val choices = mutableListOf<FillChoice>()
        if (FieldRole.NEW_PASSWORD in form.fields) {
            choices.add(FillChoice("Generate password", "PassVault", selections.issue(Bound(context, null, form))))
        }
        if (fields.isNotEmpty()) {
            port.candidates(context, fields).take(20 - choices.size).mapTo(choices) {
                FillChoice(it.maskedUser, "PassVault", selections.issue(Bound(context, it.handle, form)))
            }
        }
        return FillSelection(session, choices)
    }

    override suspend fun unlock(activity: Activity, target: AndroidFillTarget, form: ParsedForm): FillResponse? {
        val password = promptVaultPassword(activity, "Unlock PassVault") ?: return null
        val unlocked = try { vault.unlock(password).isSuccess } finally { password.clear() }
        return if (unlocked) selectUnlocked(activity, target, form) else null
    }

    private suspend fun selectUnlocked(activity: Activity, target: AndroidFillTarget, form: ParsedForm): FillResponse? {
        val opened = requireNotNull(port.session())
        return try {
            val choices = list(target, form)
            check(choices.session == opened)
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
        val view = RemoteViews(packageName, android.R.layout.simple_list_item_1).apply {
            setTextViewText(android.R.id.text1, "PassVault")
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
        val operation = if (selected == null) "Create" else "Update"
        val user = username?.concatToString().orEmpty()
        return FillChoice("$operation $user", "PassVault", selections.issue(Bound(context, preview, form)))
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
        val labels = choices.map { "${it.maskedAccount} · ${it.vaultName}" }.toTypedArray()
        val dialog = AlertDialog.Builder(activity).setTitle(target.webOrigin ?: target.caller.packageName)
            .setItems(labels) { _, index -> continuation.resume(choices[index]) }
            .setOnCancelListener { continuation.resume(null) }.show()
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
        isSaveEnabled = false
        importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
    }
    val dialog = AlertDialog.Builder(activity).setTitle(title).setView(input)
        .setPositiveButton(android.R.string.ok) { _, _ ->
            val chars = CharArray(input.length()) { input.text[it] }
            input.text.clear()
            try { result.resume(SensitiveText.from(chars)) } finally { chars.fill('\u0000') }
        }.setOnCancelListener { input.text.clear(); result.resume(null) }.show()
    result.invokeOnCancellation { activity.runOnUiThread { input.text.clear(); dialog.dismiss() } }
}

