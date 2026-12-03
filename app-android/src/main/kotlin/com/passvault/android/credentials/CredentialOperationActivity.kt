package com.passvault.android.credentials

import android.content.Intent
import android.os.Bundle
import android.service.credentials.CreateCredentialRequest
import android.service.credentials.CredentialProviderService
import android.service.credentials.GetCredentialRequest
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext

@RequiresApi(34)
class CredentialOperationActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
        val ticket = intent.action?.let(credentialRequests::take)
        val backend = GlobalContext.get().getOrNull<CredentialVault>()
        if (savedInstanceState != null || ticket == null || backend == null) {
            finish()
            return
        }
        lifecycleScope.launch { perform(backend, ticket) }
    }

    private suspend fun perform(backend: CredentialVault, ticket: CredentialTicket) {
        val window = GlobalContext.get().get<CredentialUnlockWindow>()
        var active = ticket
        try {
            val result = runCatching {
                check(ticket.session == backend.session())
                if (ticket.creating && ticket.session.isEmpty()) {
                    val session = requireNotNull(window.unlock(this))
                    active = CredentialTicket(
                        ticket.caller, ticket.type, true, ticket.candidate, session, ticket.handle, ticket.optionId,
                    )
                }
                when {
                    active.type == UNLOCK -> unlock(backend, active)
                    active.creating -> create(backend, active)
                    else -> get(backend, active)
                }
            }.getOrNull()
            if (result != null && (active.type == UNLOCK || active.session == backend.session())) {
                setResult(RESULT_OK, result)
            }
        } finally {
            if (active.type != UNLOCK) window.end(active.session)
            finish()
        }
    }

    private suspend fun unlock(backend: CredentialVault, ticket: CredentialTicket): Intent? {
        val request = requireNotNull(intent.getParcelableExtra(
            CredentialProviderService.EXTRA_BEGIN_GET_CREDENTIAL_REQUEST,
            android.service.credentials.BeginGetCredentialRequest::class.java,
        ))
        val caller = request.callingAppInfo?.let { requireNotNull(verify(it, backend.browserPins)) }
        val options = request.beginGetCredentialOptions.map { it.id to it.type }
        require(ticket.caller == caller && options == ticket.unlockOptions)
        val window = GlobalContext.get().get<CredentialUnlockWindow>()
        val session = window.unlock(this) ?: return null
        var complete = false
        try {
            val response = android.service.credentials.BeginGetCredentialResponse.Builder()
            for (option in request.beginGetCredentialOptions) {
                for (handle in backend.choices(caller, option.type, option.candidateQueryData, false).take(20)) {
                    val entry = CredentialTicket(
                        caller, option.type, false, option.candidateQueryData, session, handle, option.id,
                    )
                    val slice = backend.presentation(entry, pending(entry))
                    response.addCredentialEntry(android.service.credentials.CredentialEntry(option, slice))
                }
            }
            check(backend.session() == session)
            val result = Intent().putExtra(
                CredentialProviderService.EXTRA_BEGIN_GET_CREDENTIAL_RESPONSE, response.build(),
            )
            complete = true
            return result
        } finally {
            if (!complete) window.end(session)
        }
    }

    private suspend fun get(backend: CredentialVault, ticket: CredentialTicket): Intent? {
        val request = requireNotNull(intent.getParcelableExtra(
            CredentialProviderService.EXTRA_GET_CREDENTIAL_REQUEST, GetCredentialRequest::class.java,
        ))
        val caller = requireNotNull(verify(request.callingAppInfo, backend.browserPins))
        require(ticket.caller == null || caller == ticket.caller)
        val option = request.credentialOptions.single {
            it.type == ticket.type && matches(ticket.candidate, it.candidateQueryData)
        }
        val data = option.credentialRetrievalData
        val response = backend.get(this, ticket, caller, data, clientDataHash(data)) ?: return null
        require(response.credential.type == ticket.type)
        return Intent().putExtra(CredentialProviderService.EXTRA_GET_CREDENTIAL_RESPONSE, response)
    }

    private suspend fun create(backend: CredentialVault, ticket: CredentialTicket): Intent? {
        val request = requireNotNull(intent.getParcelableExtra(
            CredentialProviderService.EXTRA_CREATE_CREDENTIAL_REQUEST, CreateCredentialRequest::class.java,
        ))
        val caller = requireNotNull(verify(request.callingAppInfo, backend.browserPins))
        require(ticket.caller == null || caller == ticket.caller)
        require(request.type == ticket.type && matches(ticket.candidate, request.data))
        val response = backend.create(this, ticket, caller, request.data, clientDataHash(request.data)) ?: return null
        return Intent().putExtra(CredentialProviderService.EXTRA_CREATE_CREDENTIAL_RESPONSE, response)
    }

    @Suppress("DEPRECATION")
    private fun matches(begin: Bundle, final: Bundle): Boolean = begin.keySet().all { key ->
        if (key == "android.service.credentials.BeginGetCredentialOption.BUNDLE_ID_KEY" && !final.containsKey(key)) {
            // Android appends this option identifier only to the begin bundle.
            true
        } else final.containsKey(key) && java.util.Objects.deepEquals(begin[key], final[key])
    }
}
