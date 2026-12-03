package com.passvault.android.autofill

import android.app.PendingIntent
import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.os.Build
import android.os.CancellationSignal
import android.service.autofill.AutofillService
import android.service.autofill.Dataset
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.SaveCallback
import android.service.autofill.SaveInfo
import android.service.autofill.SaveRequest
import android.widget.RemoteViews
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext

@RequiresApi(26)
internal fun Context.verifiedForm(
    structure: AssistStructure, vault: AutofillVault,
): Pair<AndroidFillTarget, ParsedForm>? {
    val form = StructureParser.parse(structure) ?: return null
    val caller = AndroidTargetVerifier.installed(packageManager, structure.activityComponent.packageName)
    return caller?.let { vault.verify(it, form) }?.let { it to form }
}

@RequiresApi(26)
class PassVaultAutofillService : AutofillService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))

    override fun onFillRequest(request: FillRequest, cancellationSignal: CancellationSignal, callback: FillCallback) {
        val job = scope.launch {
            val response = runCatching {
                val vault = GlobalContext.get().getOrNull<AutofillVault>() ?: return@runCatching null
                val structure = request.fillContexts.lastOrNull()?.structure ?: return@runCatching null
                val (target, form) = verifiedForm(structure, vault) ?: return@runCatching null
                if (!target.acceptsRequestFlags(request.flags)) return@runCatching null
                buildResponse(target, form, vault.list(target, form), request)
            }.getOrNull()
            if (!cancellationSignal.isCanceled) callback.onSuccess(response)
        }
        cancellationSignal.setOnCancelListener { job.cancel() }
    }

    @Suppress("DEPRECATION")
    private fun buildResponse(
        target: AndroidFillTarget, form: ParsedForm, selection: FillSelection, request: FillRequest,
    ): FillResponse? {
        val builder = FillResponse.Builder()
        val base = FillTicket(target, form.fields, selection.session, null)
        if (selection.session == null) {
            builder.setAuthentication(form.fields.values.toTypedArray(), sender(base), label("PassVault"))
        } else {
            val savable = saveInfo(form)
            if (savable == null && selection.choices.isEmpty()) return null
            savable?.let(builder::setSaveInfo)
            selection.choices.take(20).forEachIndexed { index, choice ->
                val title = "${choice.maskedAccount} · ${choice.vaultName}"
                val view = label(title)
                val dataset = Dataset.Builder(view).setAuthentication(sender(base.copy(choice = choice)))
                if (Build.VERSION.SDK_INT >= 30) {
                    inlineSuggestion(request, index, title)?.let(dataset::setInlinePresentation)
                }
                form.fields.values.forEach { dataset.setValue(it, null, null as java.util.regex.Pattern?, view) }
                builder.addDataset(dataset.build())
            }
        }
        return builder.build()
    }

    private fun saveInfo(form: ParsedForm): SaveInfo? {
        val required = form.fields[FieldRole.NEW_PASSWORD] ?: form.fields[FieldRole.CURRENT_PASSWORD]
        if (required == null) return delayedSave(form)
        var types = SaveInfo.SAVE_DATA_TYPE_PASSWORD
        form.fields[FieldRole.USERNAME]?.let { types = types or SaveInfo.SAVE_DATA_TYPE_USERNAME }
        form.fields[FieldRole.EMAIL]?.let { types = types or SaveInfo.SAVE_DATA_TYPE_EMAIL_ADDRESS }
        val builder = SaveInfo.Builder(types, arrayOf(required))
        val optional = listOfNotNull(form.fields[FieldRole.USERNAME], form.fields[FieldRole.EMAIL])
        if (optional.isNotEmpty()) builder.setOptionalIds(optional.toTypedArray())
        return builder.build()
    }

    private fun delayedSave(form: ParsedForm): SaveInfo? {
        val field = form.fields.entries.singleOrNull()
        return if (Build.VERSION.SDK_INT >= 28 && field?.key in setOf(FieldRole.USERNAME, FieldRole.EMAIL)) {
            val role = requireNotNull(field)
            val type = if (role.key == FieldRole.EMAIL) SaveInfo.SAVE_DATA_TYPE_EMAIL_ADDRESS
                else SaveInfo.SAVE_DATA_TYPE_USERNAME
            SaveInfo.Builder(type, arrayOf(role.value)).setFlags(SaveInfo.FLAG_DELAY_SAVE).build()
        } else null
    }

    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) {
        scope.launch {
            val result = runCatching { stageSave(request) }
            val confirmation = result.getOrNull()
            when {
                result.isFailure -> callback.onFailure("PassVault")
                confirmation != null && Build.VERSION.SDK_INT >= 28 -> callback.onSuccess(confirmation)
                else -> callback.onSuccess()
            }
        }
    }

    private suspend fun stageSave(request: SaveRequest): IntentSender? {
        require(request.fillContexts.size in 1..2)
        val vault = GlobalContext.get().get<AutofillVault>()
        val session = vault.session() ?: error("Locked")
        val structure = request.fillContexts.last().structure
        val (target, form) = requireNotNull(verifiedForm(structure, vault))
        val values = mutableMapOf<FieldRole, CharArray>()
        try {
            if (request.fillContexts.size == 2) {
                val prior = request.fillContexts.first().structure
                val (previousTarget, previousForm) = requireNotNull(verifiedForm(prior, vault))
                require(target == previousTarget && delayedSave(previousForm) != null)
                require(StructureParser.parse(prior) { role, node ->
                    node.autofillValue?.takeIf { it.isText }?.textValue?.let { value ->
                        require(value.length <= 4096)
                        values[role] = CharArray(value.length) { value[it] }
                    }
                } == previousForm)
            }
            val parsed = StructureParser.parse(structure) { role, node ->
                if (role != FieldRole.OTP) node.autofillValue?.takeIf { it.isText }?.textValue?.let { value ->
                    require(value.length <= 4096)
                    values.put(role, CharArray(value.length) { value[it] })?.fill('\u0000')
                }
            }
            require(parsed == form)
            val password = submittedPassword(form.fields.keys, values)
            val ids = if (Build.VERSION.SDK_INT >= 28) request.datasetIds.orEmpty().distinct() else emptyList()
            require(ids.size <= 1)
            val username = values[FieldRole.USERNAME] ?: values[FieldRole.EMAIL]
            val choice = vault.propose(target, form, username, password, ids.singleOrNull())
            check(vault.session() == session)
            return choice?.let {
                if (Build.VERSION.SDK_INT >= 28) sender(FillTicket(target, form.fields, session, it, save = true))
                else { check(vault.commit(target, session, it.handle)); null }
            }
        } finally {
            values.values.forEach { it.fill('\u0000') }
        }
    }

    private fun sender(ticket: FillTicket): IntentSender {
        val intent = Intent(this, ProviderAuthActivity::class.java).setAction(fillRequests.issue(ticket))
        val mutable = if (Build.VERSION.SDK_INT >= 31 && !ticket.save) PendingIntent.FLAG_MUTABLE else 0
        val flags = if (ticket.save) PendingIntent.FLAG_IMMUTABLE else mutable
        return PendingIntent.getActivity(this, 0, intent, flags or PendingIntent.FLAG_ONE_SHOT).intentSender
    }

    private fun label(text: String) = RemoteViews(packageName, android.R.layout.simple_list_item_1).apply {
        setTextViewText(android.R.id.text1, text)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

internal fun submittedPassword(roles: Set<FieldRole>, values: Map<FieldRole, CharArray>): CharArray {
    val role = if (FieldRole.NEW_PASSWORD in roles) FieldRole.NEW_PASSWORD else FieldRole.CURRENT_PASSWORD
    val password = requireNotNull(values[role])
    require(password.isNotEmpty())
    require(FieldRole.CONFIRM_PASSWORD !in roles || values[FieldRole.CONFIRM_PASSWORD]?.contentEquals(password) == true)
    return password
}
