@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.passvault.core.security.breach

import com.passvault.core.domain.repository.BreachLookup
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.CoreCrypto.CC_SHA1
import platform.Foundation.NSData
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSObject
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLSessionTaskDelegateProtocol
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.setValue
import platform.posix.memcpy

actual fun platformBreachLookup(): BreachLookup? =
    BreachMonitorService(IosBreachRangeClient).lookup(BreachCheckConsent.OPTED_IN)

actual fun platformOfflineBreachPicker(): (suspend () -> BreachLookup?)? = null

internal actual fun breachSha1(password: ByteArray): ByteArray = ByteArray(20).also { digest ->
    digest.usePinned { output ->
        password.usePinned { input ->
            CC_SHA1(
                if (password.isEmpty()) null else input.addressOf(0),
                password.size.toUInt(),
                output.addressOf(0).reinterpret<UByteVar>(),
            )
        }
    }
}

private object IosBreachRangeClient : BreachRangeClient {
    override suspend fun range(prefix: String): String {
        require(prefix.matches(Regex("[0-9A-F]{5}")))
        val request = NSMutableURLRequest.requestWithURL(
            requireNotNull(NSURL.URLWithString("https://api.pwnedpasswords.com/range/$prefix")),
        )
        request.setValue("true", forHTTPHeaderField = "Add-Padding")
        val configuration = NSURLSessionConfiguration.ephemeralSessionConfiguration.apply {
            timeoutIntervalForRequest = 5.0
            timeoutIntervalForResource = 10.0
            HTTPShouldSetCookies = false
        }
        return suspendCancellableCoroutine { continuation ->
            val session = NSURLSession.sessionWithConfiguration(configuration, RedirectDenier(), null)
            val task = session.dataTaskWithRequest(request) { data, response, error ->
                session.finishTasksAndInvalidate()
                continuation.resumeWith(runCatching {
                    check(error == null && (response as? NSHTTPURLResponse)?.statusCode == 200L)
                    requireNotNull(data).boundedText()
                })
            }
            continuation.invokeOnCancellation { session.invalidateAndCancel() }
            task.resume()
        }
    }

    private fun NSData.boundedText(): String {
        require(length in 1uL..MAX_RANGE_BYTES.toULong())
        val bytes = ByteArray(length.toInt())
        bytes.usePinned { memcpy(it.addressOf(0), this.bytes, length) }
        return bytes.decodeToString(throwOnInvalidSequence = true)
    }

    private class RedirectDenier : NSObject(), NSURLSessionTaskDelegateProtocol {
        override fun URLSession(
            session: NSURLSession,
            task: NSURLSessionTask,
            willPerformHTTPRedirection: NSHTTPURLResponse,
            newRequest: NSURLRequest,
            completionHandler: (NSURLRequest?) -> Unit,
        ) {
            completionHandler(null)
        }
    }
}
