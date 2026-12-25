package com.passvault.android.credentials

import android.app.PendingIntent
import android.content.Intent
import android.credentials.ClearCredentialStateException
import android.credentials.CreateCredentialException
import android.credentials.Credential
import android.credentials.GetCredentialException
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import android.service.credentials.BeginCreateCredentialRequest
import android.service.credentials.BeginCreateCredentialResponse
import android.service.credentials.BeginGetCredentialRequest
import android.service.credentials.BeginGetCredentialResponse
import android.service.credentials.CallingAppInfo
import android.service.credentials.ClearCredentialStateRequest
import android.service.credentials.CreateEntry
import android.service.credentials.CredentialEntry
import android.service.credentials.CredentialProviderService
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext

@RequiresApi(34)
class PassVaultCredentialProviderService : CredentialProviderService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
    private val vault get() = GlobalContext.get().getOrNull<CredentialVault>()

    override fun onBeginGetCredential(
        request: BeginGetCredentialRequest, cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<BeginGetCredentialResponse, GetCredentialException>,
    ) {
        val job = scope.launch {
            try {
                cancellationSignal.throwIfCanceled()
                val response = BeginGetCredentialResponse.Builder()
                val backend = vault
                if (backend != null) {
                    val caller = verifyOptional(request.callingAppInfo, backend)
                    addGetEntries(response, backend, caller, request)
                }
                cancellationSignal.throwIfCanceled()
                callback.onResult(response.build())
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                callback.onError(GetCredentialException(GetCredentialException.TYPE_INTERRUPTED))
            }
        }
        cancellationSignal.setOnCancelListener { job.cancel() }
    }

    private suspend fun addGetEntries(
        response: BeginGetCredentialResponse.Builder, backend: CredentialVault,
        caller: CredentialCaller?, request: BeginGetCredentialRequest,
    ) {
        val options = request.beginGetCredentialOptions
        require(options.size in 1..20)
        if (backend.session().isEmpty()) {
            val ticket = CredentialTicket(
                caller, UNLOCK, false, Bundle(), "", "", null, options.map { it.id to it.type },
            )
            val presentation = backend.presentation(ticket, pending(ticket))
            response.addAuthenticationAction(android.service.credentials.Action(presentation))
        } else {
            for (option in options) {
                val choices = tickets(backend, caller, option.type, option.candidateQueryData, false, option.id)
                for (ticket in choices) {
                    response.addCredentialEntry(CredentialEntry(option, backend.presentation(ticket, pending(ticket))))
                }
            }
        }
    }

    override fun onBeginCreateCredential(
        request: BeginCreateCredentialRequest, cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<BeginCreateCredentialResponse, CreateCredentialException>,
    ) {
        val job = scope.launch {
            try {
                cancellationSignal.throwIfCanceled()
                val response = BeginCreateCredentialResponse.Builder()
                vault?.let { backend ->
                    val caller = verifyOptional(request.callingAppInfo, backend)
                    for (ticket in tickets(backend, caller, request.type, request.data, true, null)) {
                        response.addCreateEntry(CreateEntry(backend.presentation(ticket, pending(ticket))))
                    }
                }
                cancellationSignal.throwIfCanceled()
                callback.onResult(response.build())
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                callback.onError(CreateCredentialException(CreateCredentialException.TYPE_INTERRUPTED))
            }
        }
        cancellationSignal.setOnCancelListener { job.cancel() }
    }

    private fun verifyOptional(info: CallingAppInfo?, backend: CredentialVault) =
        info?.let { requireNotNull(verify(it, backend.browserPins)) }

    private suspend fun tickets(
        backend: CredentialVault, caller: CredentialCaller?, type: String, constraints: Bundle, create: Boolean,
        optionId: String?,
    ): List<CredentialTicket> {
        if (type !in setOf(Credential.TYPE_PASSWORD_CREDENTIAL, PUBLIC_KEY)) return emptyList()
        val session = backend.session()
        return backend.choices(caller, type, constraints, create).take(20).map {
            CredentialTicket(caller, type, create, constraints.deepCopy(), session, it, optionId)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClearCredentialState(
        request: ClearCredentialStateRequest, cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<Void?, ClearCredentialStateException>,
    ) {
        runCatching {
            credentialRequests.revoke()
            vault?.let { it.revoke(requireNotNull(verify(request.callingAppInfo, it.browserPins))) }
        }.fold({ callback.onResult(null) }) {
            callback.onError(ClearCredentialStateException(ClearCredentialStateException.TYPE_UNKNOWN))
        }
    }
}

@RequiresApi(34)
internal fun android.content.Context.pending(ticket: CredentialTicket): PendingIntent {
    val intent = Intent(this, CredentialOperationActivity::class.java).setAction(credentialRequests.issue(ticket))
    return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT)
}

