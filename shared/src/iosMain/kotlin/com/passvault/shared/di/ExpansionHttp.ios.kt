@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.passvault.shared.di

import com.passvault.core.sync.transport.SyncHttpClient
import com.passvault.core.sync.transport.SyncRequest
import com.passvault.core.sync.transport.SyncResponse
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.suspendCancellableCoroutine
import okio.Buffer
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionTask
import platform.Foundation.create
import platform.Foundation.setHTTPBody
import platform.Foundation.setHTTPMethod
import platform.Foundation.setValue
import platform.darwin.NSObject
import platform.posix.memcpy

internal actual fun expansionHttpClient(): SyncHttpClient = SyncHttpClient(IosExpansionHttp::execute)

private object IosExpansionHttp {
    suspend fun execute(request: SyncRequest): SyncResponse {
        val url = requireNotNull(NSURL.URLWithString(request.url))
        require(url.scheme == "https")
        val native = NSMutableURLRequest.requestWithURL(url).apply {
            setHTTPMethod(request.method)
            request.headers.forEach { (header, value) -> setValue(value, forHTTPHeaderField = header) }
            request.body?.takeIf { it.isNotEmpty() }?.let { body ->
                setHTTPBody(body.usePinned { NSData.create(bytes = it.addressOf(0), length = body.size.toULong()) })
            }
        }
        val configuration = NSURLSessionConfiguration.ephemeralSessionConfiguration.apply {
            timeoutIntervalForRequest = 10.0
            timeoutIntervalForResource = 30.0
            HTTPShouldSetCookies = false
            URLCredentialStorage = null
            URLCache = null
        }
        return suspendCancellableCoroutine { continuation ->
            val receiver = BoundedResponse(continuation::resumeWith)
            val session = NSURLSession.sessionWithConfiguration(configuration, receiver, null)
            continuation.invokeOnCancellation { session.invalidateAndCancel() }
            session.dataTaskWithRequest(native).resume()
        }
    }
}

private class BoundedResponse(
    private val finish: (Result<SyncResponse>) -> Unit,
) : NSObject(), NSURLSessionDataDelegateProtocol {
    private val buffer = Buffer()

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveData: NSData,
    ) {
        if (didReceiveData.length > (MAX_RESPONSE_BYTES - buffer.size).toULong()) {
            dataTask.cancel()
            return
        }
        if (didReceiveData.length != 0uL) {
            val chunk = ByteArray(didReceiveData.length.toInt())
            chunk.usePinned { memcpy(it.addressOf(0), didReceiveData.bytes, didReceiveData.length) }
            buffer.write(chunk)
        }
    }

    override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
        session.finishTasksAndInvalidate()
        finish(runCatching {
            check(didCompleteWithError == null)
            val response = task.response as NSHTTPURLResponse
            val etag = response.allHeaderFields.entries.firstOrNull {
                (it.key as? String)?.equals("ETag", ignoreCase = true) == true
            }?.value as? String
            SyncResponse(response.statusCode.toInt(), etag, buffer.readByteArray())
        })
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        willPerformHTTPRedirection: NSHTTPURLResponse,
        newRequest: NSURLRequest,
        completionHandler: (NSURLRequest?) -> Unit,
    ) {
        completionHandler(null)
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024L
    }
}
