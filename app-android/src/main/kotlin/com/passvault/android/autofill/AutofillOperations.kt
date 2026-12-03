package com.passvault.android.autofill

import android.app.Activity
import android.os.SystemClock
import android.service.autofill.Dataset
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.view.autofill.AutofillId
import androidx.annotation.RequiresApi
import java.util.UUID

internal data class AndroidFillTarget(val caller: InstalledCaller, val webOrigin: String?) {
    fun acceptsRequestFlags(flags: Int): Boolean =
        flags and FillRequest.FLAG_COMPATIBILITY_MODE_REQUEST == 0 || webOrigin != null

    override fun toString() = "AndroidFillTarget([redacted])"
}

internal data class FillChoice(val maskedAccount: String, val vaultName: String, val handle: String) {
    override fun toString() = "FillChoice([redacted])"
}
internal data class FillSelection(val session: String?, val choices: List<FillChoice>) {
    override fun toString() = "FillSelection([redacted])"
}

/** Vault-process adapter. All releases and writes must recheck both the session and the bound opaque handle. */
@RequiresApi(26)
internal interface AutofillVault {
    fun verify(caller: InstalledCaller, form: ParsedForm): AndroidFillTarget?
    suspend fun list(target: AndroidFillTarget, form: ParsedForm): FillSelection
    suspend fun unlock(activity: Activity, target: AndroidFillTarget, form: ParsedForm): FillResponse?
    suspend fun resolve(target: AndroidFillTarget, form: ParsedForm, session: String, handle: String): Dataset?
    suspend fun propose(
        target: AndroidFillTarget, form: ParsedForm, username: CharArray?, password: CharArray, selected: String?,
    ): FillChoice?
    suspend fun session(): String?
    suspend fun commit(target: AndroidFillTarget, session: String, handle: String): Boolean
}

internal data class FillTicket(
    val target: AndroidFillTarget,
    val fields: Map<FieldRole, AutofillId>,
    val session: String?,
    val choice: FillChoice?,
    val save: Boolean = false,
) {
    override fun toString() = "FillTicket([redacted])"
}

internal class OneUseRequests<T>(private val now: () -> Long) {
    private data class Entry<T>(val time: Long, val value: T) {
        override fun toString() = "Entry([redacted])"
    }
    private val requests = mutableMapOf<String, Entry<T>>()

    private companion object {
        val expiry = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "PassVault request expiry").apply { isDaemon = true }
        }
    }

    @Synchronized
    fun issue(value: T): String {
        val time = now()
        requests.entries.removeAll { time - it.value.time >= 30_000 }
        require(requests.size < 128)
        val token = UUID.randomUUID().toString()
        requests[token] = Entry(time, value)
        expiry.schedule({ synchronized(this) { requests.remove(token) } }, 30, java.util.concurrent.TimeUnit.SECONDS)
        return token
    }

    @Synchronized
    fun take(id: String): T? = requests.remove(id)?.takeIf { now() - it.time in 0 until 30_000 }?.value

    @Synchronized
    fun revoke() = requests.clear()
}

internal val fillRequests = OneUseRequests<FillTicket>(SystemClock::elapsedRealtime)
