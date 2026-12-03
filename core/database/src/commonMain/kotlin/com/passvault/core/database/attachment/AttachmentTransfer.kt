package com.passvault.core.database.attachment

import com.passvault.core.domain.repository.AttachmentContentSink
import com.passvault.core.domain.repository.AttachmentContentSource
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Back-pressure limits decrypted data to the active chunks, including when source and target share a slot. */
internal suspend fun <T> transferAttachment(
    name: String,
    size: Long,
    decrypt: suspend (AttachmentContentSink) -> Unit,
    import: suspend (AttachmentContentSource) -> T,
): T = coroutineScope {
    val chunks = Channel<ByteArray>(Channel.RENDEZVOUS, onUndeliveredElement = { it.fill(0) })
    val producer = launch {
        try {
            decrypt(object : AttachmentContentSink {
                override suspend fun write(buffer: ByteArray, byteCount: Int) = chunks.send(buffer.copyOf(byteCount))
                override suspend fun commit() = Unit
                override suspend fun abort() = Unit
            })
        } finally {
            chunks.close()
        }
    }
    val source = object : AttachmentContentSource {
        override val displayName = name
        override val declaredSizeBytes = size
        override val claimedMimeType: String? = null
        var current: ByteArray? = null
        var offset = 0

        override suspend fun read(buffer: ByteArray): Int {
            val bytes = current ?: chunks.receiveCatching().getOrNull()?.also { current = it } ?: return -1
            val count = minOf(buffer.size, bytes.size - offset)
            bytes.copyInto(buffer, 0, offset, offset + count)
            offset += count
            if (offset == bytes.size) {
                bytes.fill(0)
                current = null
                offset = 0
            }
            return count
        }

        override suspend fun close() {
            current?.fill(0)
            chunks.cancel()
        }
    }
    try {
        import(source)
    } finally {
        source.close()
        producer.cancel()
    }
}
