package com.passvault.core.sync.transport

actual fun platformHttpClient(appleClient: SyncHttpClient?): SyncHttpClient = UrlConnectionSyncClient()
