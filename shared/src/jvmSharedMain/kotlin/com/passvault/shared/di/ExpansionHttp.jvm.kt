package com.passvault.shared.di

import com.passvault.core.sync.transport.SyncHttpClient
import com.passvault.core.sync.transport.platformHttpClient

internal actual fun expansionHttpClient(): SyncHttpClient = platformHttpClient()
