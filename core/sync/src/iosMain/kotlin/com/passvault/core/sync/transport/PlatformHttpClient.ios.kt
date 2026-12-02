package com.passvault.core.sync.transport

actual fun platformHttpClient(appleClient: SyncHttpClient?): SyncHttpClient =
    requireNotNull(appleClient) { "Provide the host URLSession adapter" }
