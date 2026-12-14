package com.example.agyandroid.compose.data

/** One recovery per held message, shared by timeout broadcasts and cancel replies.
 * Owned by the controller identity; reconnects do not reset this ledger.
 */
class QueueTimeoutRecovery {
    private data class Key(val source: Source, val cid: String, val queueId: String)
    private val recovered = mutableSetOf<Key>()

    @Synchronized
    fun recover(
        source: Source,
        frame: ServerFrame,
        before: QueuedSend?,
        restore: (QueuedSend) -> Unit
    ): Boolean {
        if (frame.reason != "timeout" || frame.type !in setOf(
                SERVER_DESKTOP_QUEUE_CLEARED, SERVER_QUEUE_CANCEL_RESULT
            )) return false
        val queueId = frame.queueId.ifEmpty { before?.queueId.orEmpty() }
        if (queueId.isEmpty() || frame.cid.isEmpty()) return false
        val key = Key(source, frame.cid, queueId)
        if (key in recovered) return false
        val item = QueuedSend(
            queueId = queueId,
            clientMessageId = before?.clientMessageId.orEmpty().ifEmpty { frame.clientMessageId },
            text = before?.text.orEmpty().ifBlank { frame.text },
            images = before?.images.orEmpty().ifEmpty { frame.images }
        )
        // An empty legacy notification must not consume a later complete reply.
        if (item.text.isBlank() && item.images.isEmpty()) return false
        restore(item)
        recovered.add(key)
        return true
    }

    @Synchronized
    fun reset() = recovered.clear()
}
