package com.example.agyandroid.compose
import com.example.agyandroid.compose.data.*
import org.junit.Assert.*
import org.junit.Test

class AcceptanceEdgeTest {
    private fun queued(id:String, version:Long)=ServerFrame(type=SERVER_DESKTOP_BUSY_QUEUED,source="desktop",cid="c1",queueId=id,text="text-$id",queueVersion=version)
    private fun snapshot(version:Long, vararg ids:String)=ServerFrame(type=SERVER_QUEUE_SNAPSHOT,source="desktop",cid="c1",queueVersion=version,queued=ids.map { QueuedItemFrame(queueId=it,text="text-$it",state="queued") })

    @Test fun bridgeRestartWhilePhoneRemainsAliveMustPreserveQueuedWords() {
        val store=ChatStore()
        store.applyFrame(queued("q1",9))
        store.applyFrame(snapshot(0))
        val conv=store.conversation(Source.Desktop,"c1")
        println("live restart queue="+conv.queuedSends)
        assertTrue("Bridge restart must preserve user content as needs-confirm",conv.queuedSends.any {it.queueId=="q1" && it.needsConfirm})
    }

    @Test fun lowerNonzeroSnapshotAfterBridgeRestartMustNotBeIgnoredForever() {
        val store=ChatStore()
        store.applyFrame(queued("old",9))
        // New bridge already has a queued item from another client before this phone reconnects.
        store.applyFrame(snapshot(1,"new"))
        val conv=store.conversation(Source.Desktop,"c1")
        println("nonzero restart queue="+conv.queuedSends.map{it.queueId})
        assertTrue("New incarnation queue must be learned on reconnect",conv.queuedSends.any{it.queueId=="new"})
    }

    @Test fun differentQueueItemsMustSurviveOutOfOrderMutationEvents() {
        val store=ChatStore()
        // Mutations are numbered under qmu, but emitted after releasing it.
        store.applyFrame(queued("q2",2))
        store.applyFrame(queued("q1",1))
        val conv=store.conversation(Source.Desktop,"c1")
        println("reordered queue="+conv.queuedSends.map{it.queueId})
        assertEquals("Independent older event must not vanish",setOf("q1","q2"),conv.queuedSends.map{it.queueId}.toSet())
    }
}
