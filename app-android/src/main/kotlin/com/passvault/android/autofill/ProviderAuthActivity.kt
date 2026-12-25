package com.passvault.android.autofill

import android.app.AlertDialog
import android.app.assist.AssistStructure
import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import android.view.WindowManager
import android.view.autofill.AutofillManager
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext

@RequiresApi(26)
class ProviderAuthActivity : ComponentActivity() {
    private var saveDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
        val ticket = intent.action?.let(fillRequests::take)
        val vault = GlobalContext.get().getOrNull<AutofillVault>()
        if (savedInstanceState != null || ticket == null || vault == null) {
            finish()
            return
        }
        if (ticket.save) {
            saveDialog = AlertDialog.Builder(this)
                .setTitle(ticket.target.webOrigin ?: ticket.target.caller.packageName)
                .setMessage(ticket.choice?.let { "${it.maskedAccount} · ${it.vaultName}" })
                .setPositiveButton(android.R.string.ok) { _, _ -> redeem(vault, ticket) }
                .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
        } else redeem(vault, ticket)
    }

    override fun onDestroy() {
        saveDialog?.dismiss()
        saveDialog = null
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun redeem(vault: AutofillVault, ticket: FillTicket) {
        lifecycleScope.launch {
            try {
                val caller = AndroidTargetVerifier.installed(packageManager, ticket.target.caller.packageName)
                if (caller != ticket.target.caller || vault.session() != ticket.session) return@launch
                if (ticket.save) {
                    val choice = requireNotNull(ticket.choice)
                    if (vault.commit(ticket.target, requireNotNull(ticket.session), choice.handle)) {
                        setResult(RESULT_OK)
                    }
                } else {
                    val structure = intent.getParcelableExtra<AssistStructure>(AutofillManager.EXTRA_ASSIST_STRUCTURE)
                    val (target, form) = structure?.let { verifiedForm(it, vault) } ?: return@launch
                    if (target == ticket.target && form.fields == ticket.fields) release(vault, ticket, form)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                setResult(RESULT_CANCELED)
            } finally {
                finish()
            }
        }
    }

    private suspend fun release(vault: AutofillVault, ticket: FillTicket, form: ParsedForm) {
        val result: Parcelable? = if (ticket.session == null) vault.unlock(this, ticket.target, form) else {
            vault.resolve(ticket.target, form, ticket.session, requireNotNull(ticket.choice).handle)
                ?.takeIf { vault.session() == ticket.session }
        }
        if (result != null) setResult(RESULT_OK, Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, result))
    }
}
