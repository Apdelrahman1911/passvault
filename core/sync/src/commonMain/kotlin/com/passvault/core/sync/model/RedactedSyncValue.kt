package com.passvault.core.sync.model

abstract class RedactedSyncValue {
    final override fun toString(): String = "[REDACTED]"
}
