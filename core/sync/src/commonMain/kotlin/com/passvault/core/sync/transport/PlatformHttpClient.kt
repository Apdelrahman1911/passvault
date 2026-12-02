package com.passvault.core.sync.transport

/** Apple hosts provide an extension-safe URLSession client with redirects disabled and bounded response bodies. */
expect fun platformHttpClient(appleClient: SyncHttpClient? = null): SyncHttpClient
